package com.livepets3d.app.anim.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.random.Random

/** Everything the engine needs from its environment (overlay window, in-app stage or a JVM test). */
interface EngineHost {
    /** Window-left x range and the window-top y when standing on the ground (screen px). */
    fun minX(): Float
    fun maxX(): Float
    fun groundY(): Float
    fun topY(): Float
    fun win(): Float
    /** Screen px per sprite px at depth 0 (how big the artwork is drawn). */
    fun spriteScale(): Float
    fun userSpeed(): Float = 1f
    /** 0.5 calm, 1 normal, 1.7 lively. */
    fun activity(): Float = 1f
    fun gravity(): Boolean = true
    fun climbing(): Boolean = true
    fun needs(): Needs
    fun modify(dHappy: Float = 0f, dHunger: Float = 0f, dEnergy: Float = 0f) {}
    fun sound(event: String, volume: Float) {}
    fun fx(kind: String, count: Int) {}
    fun others(): List<Float> = emptyList()
}

/** What the renderer draws this frame: current clip frame, optional cross-fade source, transform. */
class RenderPose {
    var file = ""; var frame = 0; var mirror = false
    var prevFile = ""; var prevFrame = 0; var prevMirror = false
    /** 0..1 weight of the current clip (1 = no cross-fade). */
    var blend = 1f
    /** Perspective scale from depth (1 near, smaller when walking away). */
    var depthScale = 1f
    /** Rotation around the window centre in degrees (wall climbing). */
    var rotation = 0f
    var shadow = 1f
    var action = "idle"
    var dir = Dir.E
    /** Sub-pixel remainder of the window position (windows move in whole pixels; the drawing doesn't). */
    var subX = 0f; var subY = 0f
}

/**
 * The animation + behaviour + locomotion core of one animal.
 *
 * Why the old movement looked unnatural and what this engine does instead:
 *  - translation speed was a fixed px/s unrelated to the walk cycle -> paws slid. Here every
 *    locomotion clip carries its ground speed, and position and clip time advance from the
 *    same playback rate, so the planted paws stay planted at every speed/size setting;
 *  - direction flips were instant mirror flips -> now the animal slows down, turns through its
 *    front view (when the artwork has one) and accelerates again;
 *  - walking "away" only shrank the picture in place -> now depth is a real coordinate:
 *    the animal moves up the screen and shrinks with perspective while the back view plays;
 *  - jumps restarted the jump clip at the apex -> takeoff / air / landing phases of the clip are
 *    mapped to the real ballistic trajectory;
 *  - clips cut hard -> 160 ms cross-fades between clips;
 *  - every animal shared the same behaviour list mapped to "idle" -> the brain only picks
 *    behaviours this animal has animations for, weighted by its personality and needs.
 */
class AnimalEngine(val lib: ClipLibrary, private val host: EngineHost, seed: Long = System.nanoTime()) {
    private val rnd = Random(seed)
    val brain = AnimalBrain(lib, rnd)
    val pose = RenderPose()

    enum class Mode { GROUND, AIR, DRAG, CLIMB, CLING, SLEEP }

    var mode = Mode.GROUND; private set
    var x = 0f; var y = 0f
    /** 0 = front of the scene (full size), 1 = far back. */
    var z = 0f; private set
    var facing = 1; private set
    var time = 0f; private set
    private var vx = 0f; private var vy = 0f
    var wall = 0; private set
    private var restX = Float.NaN

    // ------------------------------------------------------------- clip playback
    private var cur: Resolved? = null
    private var clipMs = 0f
    private var fadeT = 1f
    private var lastFrame = -1
    private var phaseRange: IntRange? = null
    var cyclesDone = 0; private set

    /** Diagnostics: per clip, screen distance travelled and clip time played while moving (sliding test). */
    val travel = HashMap<String, FloatArray>()

    private val queue = ArrayDeque<Step>()
    private var step: Step? = null
    private var stepT = 0f
    // move state
    private var v = 0f
    private var moveClip: Resolved? = null
    private var variant = 0
    // jump state
    private var jumpPhase = 0; private var airT = 0f; private var airDur = 1f
    private var fallOnly = false
    private var sleepFx = 0f
    private var climbTargetY = 0f; private var climbDir = -1; private var clingT = 0f

    val g get() = 2600f * (host.win() / 390f)
    /** The whole free screen height is the floor: z = 0 is the bottom edge, z = 1 the top. */
    private fun lift() = max(host.win() * 0.34f, host.groundY() - host.topY())
    /** Mild perspective so the animal stays recognisable everywhere on screen. */
    fun depthScale(zz: Float = z) = 1f - FAR_SHRINK * zz
    /** Depth speeds in the manifest are tuned in on-screen distance; convert to z units for this screen. */
    private fun depthRate() = host.win() * 0.5f / lift()
    /** Floor depth whose ground line puts the window top at [windowY]. */
    fun zAtWindowY(windowY: Float) = ((host.groundY() - windowY) / lift()).coerceIn(0f, 1f)
    fun groundYAt(zz: Float = z) = host.groundY() - zz * lift()

    fun currentAction(): String = (step as? Step.Pose)?.action ?: when (step) {
        is Step.Move, is Step.Turn -> "move"; is Step.Sleep -> "sleep"; is Step.Jump, is Step.Hop -> "jump"; is Step.Climb -> "climb"; else -> pose.action
    }
    fun stepName(): String = step?.javaClass?.simpleName ?: "none"

    /** Replaces the current plan (scripted demos and tests). */
    fun script(steps: List<Step>) { queue.clear(); step = null; queue.addAll(steps) }
    val pendingSteps get() = queue.size

    fun place(px: Float) { x = px.coerceIn(host.minX(), host.maxX()); y = groundYAt(); z = 0f; play(lib.pose("idle", facing)) }

    // ================================================================= clip helpers
    private fun play(r: Resolved?, keepTime: Boolean = false, fade: Float = 0.16f) {
        if (r == null) return
        val same = cur?.clip === r.clip && cur?.mirror == r.mirror
        if (same) return
        val old = cur
        if (old != null) {
            pose.prevFile = pose.file; pose.prevFrame = pose.frame; pose.prevMirror = pose.mirror
            // Seen on a real phone: blending two different poses shows two see-through dogs.
            // So only a very short blend between clips seen from the SAME side (smooths the switch),
            // and a clean cut whenever the view changes (side -> 3/4 -> back, turns, mirrored...).
            val oldView = if (old.mirror) old.clip.dir.mirrored() else old.clip.dir
            val newView = if (r.mirror) r.clip.dir.mirrored() else r.clip.dir
            val f = if (oldView == newView && old.clip.action != "turn" && r.clip.action != "turn") min(fade, MAX_FADE) else 0f
            fadeT = if (f <= 0f) 1f else 0f
            fadeDur = max(f, 1e-3f)
        }
        cur = r
        if (!keepTime) { clipMs = 0f; cyclesDone = 0 }
        phaseRange = null
        lastFrame = -1
    }
    private var fadeDur = 0.16f

    private fun frameOf(): Int {
        val c = cur?.clip ?: return 0
        val pr = phaseRange
        if (pr != null) {
            val n = pr.last - pr.first + 1
            val f = (clipMs / c.frameMs).toInt()
            return pr.first + if (c.loop || phaseLoop) Math.floorMod(f, n) else min(f, n - 1)
        }
        val f = (clipMs / c.frameMs).toInt()
        return if (c.loop) Math.floorMod(f, c.frames) else min(f, c.frames - 1)
    }
    private var phaseLoop = false

    private fun advance(dtMs: Float) {
        val c = cur?.clip ?: return
        val before = (clipMs / (c.frames * c.frameMs)).toInt()
        clipMs += dtMs
        val after = (clipMs / (c.frames * c.frameMs)).toInt()
        if (after > before) cyclesDone += after - before
    }

    // ================================================================= public events
    fun tap() {
        if (mode == Mode.SLEEP) { wake(); return }
        if (mode == Mode.CLING || mode == Mode.CLIMB) { jumpOffWall(); return }
        if (mode == Mode.DRAG) return
        host.fx("heart", 3)
        // a tap: wags its tail (or jumps for joy), sometimes barks/howls
        val react = if (lib.has("tail_wag") && rnd.nextFloat() < 0.6f) "tail_wag" else if (lib.has("happy")) "happy" else "idle"
        interrupt(listOf(Step.Pose(react, cycles = if (react == "tail_wag") 2 else 1, sound = brain.profile.voice.takeIf { rnd.nextFloat() < 0.5f } ?: "bark")))
        host.modify(dHappy = 3f)
    }
    fun doubleTap() {
        if (mode != Mode.GROUND && mode != Mode.AIR) return
        host.fx("star", 8)
        if (host.gravity() && lib.has("jump")) interrupt(listOf(Step.Jump(0f, 0.55f), Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1)))
        else interrupt(listOf(Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 2)))
    }
    /** Long press / gentle petting. */
    fun petted() {
        if (mode == Mode.SLEEP) { host.fx("heart", 3); host.sound("content", 0.3f); return }
        if (mode != Mode.GROUND && mode != Mode.AIR) return
        host.fx("heart", 5); host.sound("content", 0.45f)
        interrupt(listOf(Step.Pose(pettingAction(), 2.6f)))
        host.modify(dHappy = 5f); brain.onEvent("petted", time)
    }
    fun feed() {
        if (mode == Mode.CLIMB || mode == Mode.CLING) jumpOffWall()
        if (mode == Mode.SLEEP) wake()
        host.modify(dHappy = 6f, dHunger = -35f); brain.onEvent("fed", time)
        // runs to its bowl, then eats
        val b = places().bowl
        val far = abs(b.x - x) > host.win() * 1.5f
        interrupt(listOf(Step.Move(b.x, b.z, if (far) "run" else "walk"), Step.Pose(if (lib.has("eat")) "eat" else "idle", cycles = 2, sound = "eat", fx = "crumb"),
            Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1, fx = "heart")))
    }
    fun playToy() {
        if (mode == Mode.CLIMB || mode == Mode.CLING) jumpOffWall()
        if (mode == Mode.SLEEP) wake()
        host.modify(dHappy = 14f, dEnergy = -8f, dHunger = 4f); brain.onEvent("played", time)
        interrupt(listOf(Step.Pose(if (lib.has("play")) "play" else "happy", cycles = 3, fx = "note"),
            Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1)))
    }
    fun nap() {
        if (mode == Mode.CLIMB || mode == Mode.CLING) jumpOffWall()
        interrupt(listOf(Step.Sleep(14f)))
    }
    /** Walk/run toward a point (finger follow on the in-app stage). */
    fun follow(targetX: Float, targetZ: Float = z) {
        if (mode == Mode.SLEEP) wake()
        if (mode != Mode.GROUND) return
        val far = abs(targetX - x) > host.win() * 1.2f
        val gait = if (far && abs(targetZ - z) < 0.1f) "run" else "walk"
        val s = step
        if (s is Step.Move && following) { step = Step.Move(targetX, targetZ, gait); return }
        following = true
        interrupt(listOf(Step.Move(targetX, targetZ, gait), Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1)))
    }
    /** Finger lifted: finish the current walk, then back to its own life. */
    fun stopFollowing() { following = false }
    private var following = false

    /** Slow stroking over the animal: keeps the petting reaction going instead of restarting it. */
    fun stroke() {
        val s = step
        if (mode == Mode.GROUND && s is Step.Pose && s.action == pettingAction() && stepT < s.seconds) {
            stepT = max(0f, stepT - 0.8f); host.fx("heart", 2); host.modify(dHappy = 1f); return
        }
        petted()
    }
    private fun pettingAction() = when { lib.has("touch_reaction") -> "touch_reaction"; lib.has("tail_wag") -> "tail_wag"; lib.has("happy") -> "happy"; else -> "idle" }

    fun dragStart() {
        mode = Mode.DRAG; wall = 0; queue.clear(); step = null; z = 0f
        host.sound("whoosh", 0.25f)
        playPhase("jump", "air", loop = true)
    }
    fun dragTo(nx: Float, ny: Float, vxHint: Float) {
        x = nx; y = ny
        if (abs(vxHint) > host.win() * 0.6f) facing = if (vxHint > 0) 1 else -1
        val c = cur ?: return
        if (c.mirror != (facing < 0) && c.clip.dir.horizontal) {
            val r = lib.pose("jump", facing) ?: return
            play(r, keepTime = true, fade = 0.1f); phaseRange = r.clip.phases["air"]; phaseLoop = true
        }
    }

    fun release(velX: Float, velY: Float) {
        val nearL = x < host.minX() + host.win() * 0.2f; val nearR = x > host.maxX() - host.win() * 0.2f
        if (host.climbing() && lib.has("climb") && (nearL || nearR) && y < groundYAt(0f) - host.win() * 0.6f) {
            wall = if (nearR) 1 else -1; x = if (wall > 0) host.maxX() else host.minX()
            facing = wall; mode = Mode.CLING; clingT = 3f; play(lib.pose("climb", facing)); return
        }
        x = x.coerceIn(host.minX(), host.maxX())
        y = y.coerceAtMost(groundYAt(0f))
        if (host.gravity()) {
            // lands on the floor a little below where it was let go (short, natural drop)
            z = zAtWindowY(y + host.win() * 0.14f)
            vx = (velX * 0.3f).coerceIn(-host.win() * 2.5f, host.win() * 2.5f); vy = min(velY * 0.3f, host.win() * 1.2f)
            if (abs(vx) > host.win() * 0.15f) facing = if (vx > 0) 1 else -1
            startFall()
        } else { z = zAtWindowY(y); land() }
    }

    private var pending: List<Step>? = null
    private fun interrupt(steps: List<Step>) {
        if (mode == Mode.AIR || mode == Mode.DRAG) { pending = steps; return }   // react right after landing
        queue.clear(); step = null
        if (mode == Mode.SLEEP) mode = Mode.GROUND
        queue.addAll(steps)
    }

    private fun wake() {
        mode = Mode.GROUND; queue.clear(); step = null
        host.modify(dEnergy = 10f)
        // no wake-up artwork yet: a slow 0.5 s cross-fade from sleep into idle instead of a cut
        val a = if (lib.has("wakeup")) "wakeup" else "idle"
        play(lib.pose(a, facing), fade = 0.5f)
        queue.add(Step.Pose(a, if (a == "idle") 1.2f else 0f, cycles = if (a == "idle") 0 else 1))
    }

    // ================================================================= main update
    fun update(dt0: Float) {
        val dt = min(dt0, 0.05f)
        time += dt
        if (fadeT < 1f) fadeT = min(1f, fadeT + dt / fadeDur)
        if (restX.isNaN()) restX = if (rnd.nextBoolean()) host.minX() + host.win() * 0.1f else host.maxX() - host.win() * 0.1f
        when (mode) {
            Mode.AIR -> updateAir(dt)
            Mode.DRAG -> advance(dt * 1000f * 0.6f)
            Mode.CLIMB -> updateClimb(dt)
            Mode.CLING -> { clingT -= dt; if (clingT <= 0f) { if (rnd.nextFloat() < 0.5f) jumpOffWall() else { climbDir = 1; mode = Mode.CLIMB; facing = -wall; play(lib.pose("climb", facing)) } } }
            Mode.SLEEP, Mode.GROUND -> updateSteps(dt)
        }
        writePose()
    }

    private fun nextStep() {
        if (queue.isEmpty()) {
            val n = host.needs()
            val ctx = BrainContext(time, n, x, host.minX(), host.maxX(), host.win(), host.others(),
                host.climbing() && lib.has("climb"), host.gravity(), restX, z, depthRate(), host.activity(), places())
            val m0 = brain.mood
            queue.addAll(brain.decide(ctx))
            if (brain.mood != m0) host.fx(when (brain.mood) { Mood.HAPPY -> "heart"; Mood.PLAYFUL -> "note"; Mood.CURIOUS -> "sparkle"; Mood.TIRED -> "zzz"; Mood.CALM -> "" }, 2)
        }
        step = queue.removeFirstOrNull()
        stepT = 0f
        when (val s = step) {
            is Step.Pose -> if (s.action != "__land") {
                val r = lib.pose(s.action, facing, rnd.nextInt(4)) ?: lib.pose("idle", facing)
                play(r)
                s.sound?.let { host.sound(it, 0.5f) }
                s.fx?.let { host.fx(it, 3) }
            }
            is Step.Move -> { moveDir = null; moveClip = null; variant = rnd.nextInt(6) }
            is Step.Turn -> { moveDir = null }
            is Step.Sleep -> { mode = Mode.SLEEP; play(lib.pose("sleep", facing), fade = 0.45f); sleepFx = 0.6f; host.sound("sleep", 0.15f) }
            is Step.Jump -> startJump(s)
            is Step.Hop -> startHop(s)
            is Step.Climb -> startClimb()
            is Step.Face -> { facing = s.dir; step = null }
            is Step.Call -> { s.f(); step = null }
            null -> {}
        }
    }

    private fun updateSteps(dt: Float) {
        if (step == null) nextStep()
        val s = step ?: return
        stepT += dt
        when (s) {
            is Step.Pose -> {
                advance(dt * 1000f)
                y = groundYAt()
                val done = if (s.cycles > 0) cyclesDone >= s.cycles else stepT >= s.seconds
                if (done) step = null
            }
            is Step.Move -> if (updateMove(s, dt)) {
                step = null; v *= 0.5f
                // standing poses are side views: turn the body back to the side before stopping
                val nx = queue.firstOrNull()
                if (!heading.horizontal && nx !is Step.Move && nx !is Step.Turn) queue.addFirst(Step.Turn(if (facing >= 0) Dir.E else Dir.W))
            }
            is Step.Turn -> if (updateTurn(s, dt)) step = null
            is Step.Sleep -> {
                advance(dt * 1000f); y = groundYAt()
                sleepFx -= dt; if (sleepFx <= 0f) { host.fx("zzz", 1); sleepFx = 1.6f }
                if (stepT >= s.seconds) { host.modify(dEnergy = 25f); wake() }
            }
            is Step.Jump, is Step.Hop -> updateJumpGround(dt)
            else -> step = null
        }
    }

    // ================================================================= locomotion
    /*
     * A move is a straight line on the floor, walked with ONE view of the animal (the one matching
     * the line's direction), so the picture never switches mid-walk. Before setting off the body
     * pivots from its current heading to the new one through the in-between views (e.g. side ->
     * 3/4 back -> back), or with the real turn animation for left <-> right.
     */
    /** Current body orientation (8 directions). */
    var heading = Dir.E; private set
    private var moveDir: Dir? = null
    private var lineX = 0f; private var lineY = 0f          // unit vector of the path, screen px (y = up the screen)
    private var wantDir: Dir? = null; private var wantT = 0f // follow mode: direction change must persist
    // pivot state
    private var pivotTo: Dir? = null; private var pivotStep: Dir? = null; private var pivotT = 0f; private var pivotDur = 0f
    private var pivotUsesTurnClip = false
    val pivoting get() = pivotStep != null

    private fun gaitClip(gait: String, d: Dir): Resolved? {
        val pref = if (gait == "run") listOf("run", "walk") else listOf("walk")
        for (a in pref) lib.resolve(a, d, variant)?.let { return it }
        return null
    }

    /** Screen px/s of [c] along its own direction components at rate 1 (horizontal, vertical-up). */
    private fun clipSpeedX(c: ClipInfo) = c.groundSpeed * host.spriteScale() * depthScale()
    private fun clipSpeedY(c: ClipInfo) = (if (c.depthPx > 0f) c.depthPx else c.depthSpeed * host.win() * 0.34f / max(1e-3f, host.spriteScale())) * host.spriteScale() * depthScale()

    /** Speed along a straight line (unit lx, ly) that keeps the clip's paws planted. */
    private fun lineSpeed(c: ClipInfo, cd: Dir, lx: Float, ly: Float): Float {
        val ax = abs(lx); val ay = abs(ly)
        val sx = clipSpeedX(c); val sy = clipSpeedY(c)
        return when {
            cd.horizontal -> if (sx > 0f) sx / max(ax, 0.5f) else sy
            cd.depth -> if (sy > 0f) sy / max(ay, 0.5f) else sx
            else -> if (sx > 0f) min(sx / max(ax, 0.3f), sx * 2f) else sy / max(ay, 0.3f)
        }
    }

    private val RING = arrayOf(Dir.E, Dir.NE, Dir.N, Dir.NW, Dir.W, Dir.SW, Dir.S, Dir.SE)
    private fun ringIdx(d: Dir) = RING.indexOf(d)
    /** For a half turn, rotate through the front view when possible, else through the side it faces. */
    private fun halfTurnStep(a: Int): Int {
        for (st in intArrayOf(1, -1)) if ((1..3).any { Math.floorMod(a + st * it, 8) == 6 }) return st
        for (st in intArrayOf(1, -1)) if ((1..3).any { Math.floorMod(a + st * it, 8) == (if (facing >= 0) 0 else 4) }) return st
        return 1
    }

    /** Turns the body toward [target]; @return true when facing it. */
    private fun pivot(target: Dir, dt: Float): Boolean {
        if (heading == target && pivotStep == null) return true
        if (pivotStep == null) {
            val a = ringIdx(heading); val b = ringIdx(target)
            var diff = Math.floorMod(b - a, 8)                          // steps counter-clockwise
            val turnClip = lib.clips.firstOrNull { it.action == "turn" }
            if (heading.horizontal && target == heading.mirrored() && turnClip != null) {
                // real turning artwork: authored right -> front -> left; mirrored it turns left -> right
                pivotUsesTurnClip = true; pivotStep = target
                play(Resolved(turnClip, (heading == Dir.W) == (turnClip.dir == Dir.E)), fade = 0.1f); clipMs = 0f
                turnRate = TURN_CLIP_RATE * host.userSpeed().coerceIn(0.6f, 1.6f)
                pivotDur = turnClip.durationMs / 1000f / turnRate
            } else {
                // one 45-degree step at a time; a half turn goes through the front (the nicer view)
                val dirStep = if (diff == 4) halfTurnStep(a) else if (diff < 4) 1 else -1
                val next = RING[Math.floorMod(a + dirStep, 8)]
                val r = gaitClip("walk", next)
                pivotUsesTurnClip = false; pivotStep = next
                if (r != null) { play(r, keepTime = true, fade = 0.12f) }
                turnRate = 0.55f
                pivotDur = PIVOT_STEP / host.userSpeed().coerceIn(0.6f, 1.6f)
            }
            pivotT = 0f
        }
        pivotT += dt
        advance(dt * 1000f * turnRate)                     // legs keep stepping slowly while the body turns
        y = groundYAt()
        if (pivotT >= pivotDur) {
            heading = pivotStep!!; pivotStep = null
            if (heading.dx != 0) facing = heading.dx
            moveClip = null
            return heading == target
        }
        return false
    }

    /** @return true when arrived. */
    private fun updateMove(s: Step.Move, dt: Float): Boolean {
        val tx = s.x.coerceIn(host.minX(), host.maxX()); val tz = s.z.coerceIn(0f, 1f)
        val dxPx = tx - x; val dyPx = (tz - z) * lift()
        val dist = kotlin.math.hypot(dxPx, dyPx)
        if (dist < 1.5f) { x = tx; z = tz; y = groundYAt(); moveDir = null; return true }

        val want = Dir.of(dxPx, dyPx)
        if (pivotStep != null) { pivot(pivotTo ?: want, dt); return false }
        val md = moveDir
        if (md == null) {
            // new straight line: pivot to its direction first
            if (heading != want) {
                if (v > 0.12f && moveClip != null) { v = max(0f, v - dt / 0.22f); glide(dt); return false }
                pivotTo = want; pivot(want, dt); return false
            }
            moveDir = want; wantDir = null
        } else if (want != md) {
            // target moved (finger follow): change direction only if it persists, never mid-stride jitter
            if (wantDir != want) { wantDir = want; wantT = 0f } else wantT += dt
            if (wantT > 0.25f || dist < host.win() * 0.05f) {
                if (v > 0.12f) { v = max(0f, v - dt / 0.22f); glide(dt); return false }
                moveDir = null; wantDir = null; pivotTo = want; pivot(want, dt); return false
            }
        } else wantDir = null
        val dir = moveDir!!
        val r = moveClip ?: gaitClip(s.gait, dir)?.also { play(it, keepTime = false, fade = 0.12f); moveClip = it }
        if (r == null) { x = tx; z = tz; y = groundYAt(); moveDir = null; return true }   // no artwork at all for this animal
        lineX = dxPx / dist; lineY = dyPx / dist
        val c = r.clip
        val cd = if (r.mirror) c.dir.mirrored() else c.dir
        val speed = lineSpeed(c, cd, lineX, lineY) * host.userSpeed() * brain.profile.pace.coerceIn(0.85f, 1.15f)
        // ease in from standstill, ease out near the target
        val vt = min(1f, max(0.3f, dist / max(1f, speed * 0.55f)))
        v = if (v < vt) min(vt, v + dt / ACCEL_TIME) else max(vt, v - dt / 0.3f)
        val rate = v * host.userSpeed() * brain.profile.pace.coerceIn(0.85f, 1.15f)
        advance(dt * 1000f * rate)                       // clip time and travel share the same rate -> no sliding
        val stepPx = min(dist, lineSpeed(c, cd, lineX, lineY) * rate * dt)
        val x0 = x; val z0 = z
        x = (x + lineX * stepPx).coerceIn(host.minX(), host.maxX())
        z = (z + lineY * stepPx / lift()).coerceIn(0f, 1f)
        y = groundYAt()
        val t = travel.getOrPut(c.file) { FloatArray(3) }
        t[0] += abs(x - x0) / (host.spriteScale() * depthScale()); t[1] += dt * 1000f * rate; t[2] += abs(z - z0)
        val f = frameOf()
        if (f != lastFrame) { if (f in c.steps) host.sound("step", 0.12f); lastFrame = f }
        return false
    }

    /** Coasting to a stop along the current line (before a pivot). */
    private fun glide(dt: Float) {
        val r = moveClip ?: return
        val c = r.clip; val cd = if (r.mirror) c.dir.mirrored() else c.dir
        val rate = v * host.userSpeed()
        advance(dt * 1000f * rate)
        val px = lineSpeed(c, cd, lineX, lineY) * rate * dt
        x = (x + lineX * px).coerceIn(host.minX(), host.maxX()); z = (z + lineY * px / lift()).coerceIn(0f, 1f); y = groundYAt()
    }

    /** Step.Turn: pivot in place to a heading. */
    private fun updateTurn(s: Step.Turn, dt: Float): Boolean = pivot(s.dir, dt).also { if (it) { moveClip = null } }

    private var turnRate = 0.8f

    // ================================================================= jumping & falling
    private fun playPhase(action: String, phase: String, loop: Boolean) {
        val r = lib.pose(action, facing) ?: return
        play(r, fade = 0.08f)
        phaseRange = r.clip.phases[phase]; phaseLoop = loop; clipMs = 0f
    }

    private fun startJump(s: Step.Jump) {
        if (!lib.has("jump")) { step = null; return }
        hop = null
        jumpH = s.height; jumpFwd = s.forward
        jumpPhase = 0
        playPhase("jump", "takeoff", loop = false)
        host.sound("jump", 0.2f)
    }
    private var jumpH = 0.5f; private var jumpFwd = 0.5f
    private var hop: Step.Hop? = null; private var hopZ0 = 0f

    private fun startHop(s: Step.Hop) {
        if (!lib.has("jump") || !host.gravity()) { queue.addFirst(Step.Move(s.x, s.z)); step = null; return }
        val dir = if (s.x >= x) 1 else -1
        if (dir != facing && abs(s.x - x) > 4f) {
            // turn first (with the turn artwork), then jump
            queue.addFirst(s); step = Step.Turn(if (dir > 0) Dir.E else Dir.W); moveDir = null; return
        }
        hop = s; jumpH = s.height; jumpFwd = 0f
        playPhase("jump", "takeoff", loop = false)
        host.sound("jump", 0.2f)
    }

    private fun updateJumpGround(dt: Float) {
        advance(dt * 1000f)
        val c = cur?.clip ?: run { step = null; return }
        val take = c.phases["takeoff"]
        if (take == null || clipMs >= (take.last - take.first + 1) * c.frameMs) {
            val hp = hop
            if (hp != null) {
                // ballistic arc from here to another spot of the floor
                val tx = hp.x.coerceIn(host.minX(), host.maxX()); val tz = hp.z.coerceIn(0f, 1f)
                val y1 = groundYAt(tz); val apex = max(min(y, y1) - host.win() * jumpH, host.topY())
                vy = -sqrt(2f * g * (y - apex))
                airDur = -vy / g + sqrt(2f * (y1 - apex) / g)
                vx = (tx - x) / airDur; hopZ0 = z; hopZ1 = tz
            } else {
                val h = min(host.win() * jumpH, max(host.win() * 0.05f, y - host.topY()))   // never above the screen
                vy = -sqrt(2f * g * h)
                airDur = 2f * -vy / g
                vx = facing * jumpFwd * host.win() / airDur
            }
            airT = 0f; fallOnly = false
            mode = Mode.AIR
            phaseRange = c.phases["air"]; phaseLoop = false; clipMs = 0f
        }
    }

    private fun startFall() {
        hop = null
        mode = Mode.AIR; fallOnly = true; airT = 0f
        playPhase("jump", "fall", loop = true)
        clipMs = 0f
    }

    private var hopZ1 = 0f
    private fun updateAir(dt: Float) {
        airT += dt
        if (hop != null && !fallOnly) z = hopZ0 + (hopZ1 - hopZ0) * (airT / airDur).coerceIn(0f, 1f)
        vy += g * dt
        x = (x + vx * dt).coerceIn(host.minX(), host.maxX())
        y += vy * dt
        if (y < host.topY()) { y = host.topY(); if (vy < 0f) vy = 0f }   // the top of the screen is a ceiling
        val gy = groundYAt()
        val c = cur?.clip
        if (c != null) {
            if (!fallOnly) {
                // map the clip's air frames onto the real flight time
                val air = c.phases["air"]
                if (air != null) { val n = air.last - air.first + 1; clipMs = (airT / airDur).coerceIn(0f, 0.999f) * n * c.frameMs }
            } else advance(dt * 1000f * 0.7f)
        }
        pose.shadow = (1f - (gy - y) / (host.win() * 1.5f)).coerceIn(0f, 1f)
        if (y >= gy && vy > 0f) {
            y = gy
            host.sound(if (vy > host.win() * 3.5f) "land_hard" else "land", 0.3f)
            land()
        }
    }

    private var placesCache: Places? = null; private var placesKey = 0f
    /** The animal's bed/bowl/water/toy, recomputed only when the screen size changes. */
    fun places(): Places {
        if (restX.isNaN()) restX = if (rnd.nextBoolean()) host.minX() + host.win() * 0.1f else host.maxX() - host.win() * 0.1f
        val key = host.minX() * 31f + host.maxX() * 7f + host.win()
        if (placesCache == null || key != placesKey) { placesKey = key; placesCache = Places.around(restX, 0f, host.minX(), host.maxX(), host.win()) }
        return placesCache!!
    }

    private fun land() {
        hop?.let { h -> x = h.x.coerceIn(host.minX(), host.maxX()); z = h.z.coerceIn(0f, 1f) }   // sub-frame correction
        hop = null
        vx = 0f; vy = 0f; mode = Mode.GROUND; pose.shadow = 1f; y = groundYAt()
        heading = if (facing >= 0) Dir.E else Dir.W; moveDir = null; pivotStep = null
        val r = lib.pose("jump", facing)
        val landR = r?.clip?.phases?.get("land")
        step = null
        if (r != null && landR != null) {
            play(r, fade = 0.06f); phaseRange = landR; phaseLoop = false; clipMs = 0f
            val ms = (landR.last - landR.first + 1) * r.clip.frameMs / 1000f
            // hold the landing frames, then continue the plan
            queue.addFirst(Step.Pose("__land", ms))
        }
        pending?.let { p -> pending = null; val land = queue.firstOrNull()?.takeIf { it is Step.Pose && it.action == "__land" }; queue.clear(); if (land != null) queue.add(land); queue.addAll(p) }
    }

    // ================================================================= climbing
    private fun startClimb() {
        if (!lib.has("climb") || !host.climbing()) { step = null; return }
        val gy = groundYAt()
        val side = if (x - host.minX() < host.maxX() - x) -1 else 1
        val edge = if (side > 0) host.maxX() else host.minX()
        // only from the wall itself (no teleport), facing the wall, with room above
        if (gy - host.topY() < host.win() * 1.2f || abs(x - edge) > host.win() * 0.1f || facing != side) { step = null; return }
        wall = side; x = edge
        mode = Mode.CLIMB; climbDir = -1
        climbTargetY = host.topY() + (gy - host.topY()) * (0.15f + rnd.nextFloat() * 0.45f)
        play(lib.pose("climb", facing)); pose.shadow = 0f; step = null
    }

    private fun updateClimb(dt: Float) {
        val c = cur?.clip ?: return
        val rate = host.userSpeed()
        advance(dt * 1000f * rate)
        y += climbDir * c.groundSpeed * host.spriteScale() * rate * dt
        if (climbDir < 0 && y <= climbTargetY) { y = climbTargetY; mode = Mode.CLING; clingT = 2f + rnd.nextFloat() * 4f }
        else if (climbDir > 0 && y >= groundYAt() - host.win() * 0.1f) jumpOffWall()
    }

    private fun jumpOffWall() {
        val side = wall; wall = 0
        vx = -side * host.win() * 1.1f; vy = -host.win() * 0.8f
        facing = if (side != 0) -side else facing
        startFall()
    }

    // ================================================================= output
    private fun writePose() {
        val r = cur ?: return
        pose.file = r.clip.file
        pose.frame = frameOf()
        pose.mirror = r.mirror
        pose.blend = fadeT
        pose.depthScale = depthScale()
        pose.rotation = if (mode == Mode.CLIMB || mode == Mode.CLING) -90f * wall else 0f
        if (mode == Mode.GROUND || mode == Mode.SLEEP) pose.shadow = 1f
        if (mode == Mode.CLIMB || mode == Mode.CLING) pose.shadow = 0f
        pose.action = r.clip.action
        pose.dir = if (r.mirror) r.clip.dir.mirrored() else r.clip.dir
    }

    companion object {
        const val TURN_TIME = 0.32f
        /** Longest cross-fade allowed (longer blends read as a double image on the phone). */
        const val MAX_FADE = 0.08f
        /** Time to turn the body 45 degrees (one in-between view). */
        const val PIVOT_STEP = 0.2f
        const val FAR_SHRINK = 0.22f
        /** The 12-frame turn clip is played 1.5x faster (0.8 s), close to a real puppy turning on the spot. */
        const val TURN_CLIP_RATE = 1.5f
        const val ACCEL_TIME = 0.45f
        private fun approach(a: Float, b: Float, step: Float): Float = if (abs(b - a) <= step) b else a + sign(b - a) * step
    }
}

package com.livepets3d.app.anim.engine

import kotlin.math.max
import kotlin.random.Random

/** Species personality: how much an animal likes each kind of behaviour (1 = neutral). */
class Profile(
    val walk: Float = 1f, val run: Float = 1f, val explore: Float = 1f, val stroll: Float = 1f,
    val play: Float = 1f, val rest: Float = 1f, val sleep: Float = 1f, val vocal: Float = 1f,
    val jump: Float = 1f, val climb: Float = 1f, val drink: Float = 1f, val idle: Float = 1f,
    /** Species-specific signature actions and their weights (only used when the clip exists). */
    val signature: Map<String, Float> = emptyMap(),
    /** Vocal clip name used for "barking": howl, bark, meow, roar... */
    val voice: String = "bark",
    /** Global speed feel (lion confident, elephant slow, fox quick). */
    val pace: Float = 1f,
) {
    companion object {
        val PROFILES = mapOf(
            "husky" to Profile(walk = 1f, run = 1.15f, explore = 1.1f, stroll = 1f, play = 1.3f, rest = 0.9f, sleep = 0.9f,
                vocal = 1.1f, jump = 1.3f, climb = 0.8f, signature = mapOf("howl" to 1f), voice = "howl", pace = 1.05f),
            "kitten" to Profile(run = 1.1f, explore = 1.3f, play = 1.3f, rest = 1.2f, vocal = 0.8f, jump = 1.4f, climb = 1.5f,
                signature = mapOf("groom" to 1.5f, "stretch" to 1.2f, "purr" to 0.8f), voice = "meow"),
            "puppy" to Profile(run = 1.4f, play = 1.6f, vocal = 1.1f, jump = 1.2f, signature = mapOf("tail_wag" to 1.4f), voice = "bark"),
            "penguin" to Profile(walk = 1.2f, run = 0.4f, climb = 0f, jump = 0.6f, signature = mapOf("slide" to 1.6f, "flap" to 1.3f), voice = "call", pace = 0.75f),
            "panda" to Profile(walk = 0.6f, run = 0.3f, rest = 1.6f, sleep = 1.7f, play = 0.9f, signature = mapOf("eat" to 1.5f, "roll" to 1.4f), voice = "panda", pace = 0.7f),
            "fox" to Profile(run = 1.4f, explore = 1.6f, jump = 1.4f, signature = mapOf("curious" to 1.6f), voice = "bark", pace = 1.15f),
            "lion" to Profile(walk = 1.2f, run = 0.8f, rest = 1.3f, vocal = 0.9f, signature = mapOf("stretch" to 1.5f, "roar" to 1f), voice = "roar", pace = 0.95f),
            "elephant" to Profile(walk = 1.3f, run = 0.2f, jump = 0f, climb = 0f, signature = mapOf("ears" to 1.4f, "trunk" to 1.4f), voice = "trumpet", pace = 0.6f),
        )
        fun of(name: String) = PROFILES[name] ?: Profile()
    }
}

/** Needs, 0..100 (hunger: 100 = starving). */
class Needs(val energy: Float, val happiness: Float, val hunger: Float)

/** What the brain sees when deciding. */
class BrainContext(
    val time: Float, val needs: Needs, val x: Float, val minX: Float, val maxX: Float, val win: Float,
    val others: List<Float>, val canClimb: Boolean, val gravity: Boolean, val restX: Float,
    /** Current floor depth (0 bottom of the screen .. 1 top) and z units per on-screen depth unit. */
    val z: Float = 0f, val depthRate: Float = 1f,
    /** User setting: 0.5 calm, 1 normal, 1.7 lively. Scales how often the animal does active things. */
    val activity: Float = 1f,
    /** The animal's own places on the screen. */
    val places: Places = Places.around(restX, z, minX, maxX, win),
)

class Spot(val x: Float, val z: Float)

/** Fixed places that give the animal reasons to move: its bed (home), bowl, water and toy. */
class Places(val bed: Spot, val bowl: Spot, val water: Spot, val toy: Spot, val userX: Float) {
    val home get() = bed
    companion object {
        /** Bed in one bottom corner, bowl + water in the other, toy in between, "you" at the bottom centre. */
        fun around(bedX: Float, z: Float, minX: Float, maxX: Float, win: Float): Places {
            val left = bedX - minX < maxX - bedX
            val other = if (left) maxX - win * 0.2f else minX + win * 0.2f
            val waterX = if (left) other - win * 0.75f else other + win * 0.75f
            val mid = (minX + maxX) / 2f
            return Places(Spot(bedX, 0.04f), Spot(other, 0.06f), Spot(waterX.coerceIn(minX, maxX), 0.06f), Spot(mid, 0.45f), mid)
        }
    }
}

/** Behaviour state shown by the animal; changes the weights of everything it does. */
enum class Mood { CALM, HAPPY, CURIOUS, TIRED, PLAYFUL }

/** A behaviour plan: a short sequence of engine steps. */
sealed class Step {
    class Move(val x: Float, val z: Float, val gait: String = "walk") : Step()
    class Pose(val action: String, val seconds: Float = 0f, val cycles: Int = 0, val sound: String? = null, val fx: String? = null) : Step()
    class Sleep(val seconds: Float) : Step()
    class Jump(val forward: Float, val height: Float) : Step()
    /** Jump from here to another spot of the floor (x, depth z). */
    class Hop(val x: Float, val z: Float, val height: Float) : Step()
    class Climb : Step()
    class Face(val dir: Int) : Step()
    /** Turn the body in place to a heading (through the in-between views). */
    class Turn(val dir: Dir) : Step()
    class Call(val f: () -> Unit) : Step()
}

/**
 * Weighted, need-driven behaviour selection with cooldowns, repetition penalty and personality.
 * Only behaviours whose animation clips exist for this animal are ever chosen, so every animal
 * shows its own movements instead of a shared generic set.
 */
class AnimalBrain(private val lib: ClipLibrary, private val rnd: Random) {
    val profile = Profile.of(lib.personality)
    private val cooldown = HashMap<String, Float>()
    private val history = ArrayDeque<String>()
    var lastChoice: String = ""; private set
    private var lastFoodRequest = -999f
    var mood = Mood.CALM; private set
    /** true while the animal is in its "stay in one place" part of the rhythm. */
    var settled = true; private set
    private var phaseEnd = 20f + rnd.nextFloat() * 20f
    private var happyUntil = -1f; private var playfulUntil = -1f; private var curiousUntil = -1f

    /** Something happened to the animal (petted, fed, played) - colours its mood for a while. */
    fun onEvent(e: String, t: Float) {
        when (e) { "petted", "fed" -> happyUntil = t + 45f; "played" -> playfulUntil = t + 60f }
    }

    private fun updateMood(t: Float, n: Needs) {
        mood = when {
            n.energy < 35f -> Mood.TIRED
            t < happyUntil -> Mood.HAPPY
            t < playfulUntil -> Mood.PLAYFUL
            t < curiousUntil -> Mood.CURIOUS
            else -> {
                val r = rnd.nextFloat()
                when {
                    r < 0.12f -> { curiousUntil = t + 40f + rnd.nextFloat() * 40f; Mood.CURIOUS }
                    r < 0.20f && n.energy > 55f -> { playfulUntil = t + 30f + rnd.nextFloat() * 30f; Mood.PLAYFUL }
                    n.happiness > 75f && r < 0.3f -> { happyUntil = t + 30f; Mood.HAPPY }
                    else -> Mood.CALM
                }
            }
        }
    }

    private fun moodWeight(name: String): Float = when (mood) {
        Mood.PLAYFUL -> when (name) { "play" -> 2.2f; "fetch" -> 2f; "bounce" -> 2f; "zoomies" -> 1.8f; "hop", "jump" -> 1.6f; "happy" -> 1.3f; "rest", "sleep" -> 0.4f; else -> 1f }
        Mood.CURIOUS -> when (name) { "explore" -> 2.2f; "roam" -> 1.8f; "stroll" -> 1.5f; "idle" -> 1.4f; "vocal" -> 1.3f; "sleep" -> 0.3f; else -> 1f }
        Mood.HAPPY -> when (name) { "happy" -> 2.2f; "vocal" -> 1.4f; "wander" -> 1.2f; "play" -> 1.3f; "sad", "ask_food" -> 0.5f; else -> 1f }
        Mood.TIRED -> when (name) { "rest" -> 2f; "sleep" -> 2.2f; "zoomies", "hop", "jump", "climb", "play" -> 0.3f; else -> 1f }
        Mood.CALM -> 1f
    }

    /** Like real dogs, it walks a small circle on its bed before lying down (uses the 8 walking views). */
    private fun circle(c: BrainContext, at: Spot): List<Step> {
        val r = c.win * 0.32f; val rz = c.depthRate * 0.5f
        val dir = if (rnd.nextBoolean()) 1 else -1
        return (1..5).map { k ->
            val a = Math.PI * 2 * k / 5 * dir
            Step.Move((at.x + r * kotlin.math.sin(a).toFloat()).coerceIn(c.minX, c.maxX), (at.z + rz * (1 - kotlin.math.cos(a).toFloat())).coerceIn(0f, 1f))
        } + Step.Move(at.x, at.z)
    }

    private fun pickZ(c: BrainContext, spread: Float) = (c.z + (rnd.nextFloat() * 2f - 1f) * spread).coerceIn(0f, 1f)

    private fun ready(name: String, t: Float) = (cooldown[name] ?: -1f) <= t
    private fun cool(name: String, t: Float, sec: Float) { cooldown[name] = t + sec * (0.8f + rnd.nextFloat() * 0.4f) }

    private fun pickX(c: BrainContext, minDist: Float, maxDist: Float = Float.MAX_VALUE): Float {
        var best = c.x; var bestScore = -1f
        repeat(8) {
            val tx = c.minX + rnd.nextFloat() * (c.maxX - c.minX)
            val d = kotlin.math.abs(tx - c.x)
            if (d < minDist || d > maxDist) return@repeat
            // keep away from other pets (they are obstacles), prefer free space
            val crowd = c.others.minOfOrNull { kotlin.math.abs(it - tx) } ?: Float.MAX_VALUE
            val score = minOf(crowd, c.win * 2f) + rnd.nextFloat() * c.win * 0.5f
            if (score > bestScore) { bestScore = score; best = tx }
        }
        if (bestScore < 0f) best = if (c.x - c.minX > c.maxX - c.x) c.minX + (c.x - c.minX) * rnd.nextFloat() * 0.5f else c.maxX - (c.maxX - c.x) * rnd.nextFloat() * 0.5f
        return best
    }

    fun decide(c: BrainContext): List<Step> {
        val t = c.time; val n = c.needs; val p = profile
        updateMood(t, n)
        val tired = n.energy < 25f; val sleepy = n.energy < 50f
        val hungry = n.hunger > 70f; val bored = n.happiness < 45f; val sad = n.happiness < 25f
        val opts = ArrayList<Triple<String, Float, () -> List<Step>>>()
        fun opt(name: String, w: Float, vararg needs: String, plan: () -> List<Step>) {
            if (w <= 0f || !ready(name, t) || needs.any { !lib.has(it) }) return
            var ww = w
            if (history.lastOrNull() == name) ww *= 0.25f else if (name in history) ww *= 0.6f
            ww *= moodWeight(name)
            opts.add(Triple(name, ww, plan))
        }
        // a real dog spends most of its time standing, looking, resting: long calm pauses between moves
        val act = c.activity.coerceIn(0.3f, 2f)
        val idleSec = { (2.5f + rnd.nextFloat() * 4.5f) / act }
        val A = act                      // multiplies active behaviours
        val Q = 1f / act                 // multiplies quiet behaviours
        val energyF = if (tired) 0.2f else if (sleepy) 0.6f else 1f

        val pl = c.places

        // ---- daily rhythm: ~1 minute settled in one place, then ~1 minute of moving around, and so on
        if (t >= phaseEnd) {
            settled = !settled
            val base = if (settled) 60f * (1.2f / act) else 60f * (act / 1.2f)
            phaseEnd = t + (base * (0.8f + rnd.nextFloat() * 0.4f)).coerceIn(30f, 110f)
        }
        if (settled && !tired && !(hungry && t - lastFoodRequest > 75f)) {
            // stays where it is: stands, looks around, lies down, howls, plays with its ball on the spot
            opt("stay", 30f, "idle") { listOf(Step.Pose("idle", 5f + rnd.nextFloat() * 7f)) }
            opt("curious", 7f, "curious") { cool("curious", t, 15f); listOf(Step.Pose("curious", cycles = 1), Step.Pose("idle", 2f + rnd.nextFloat() * 3f)) }
            opt("wag", 4f * (if (mood == Mood.HAPPY) 2.5f else 1f), "tail_wag") { cool("wag", t, 20f); listOf(Step.Pose("tail_wag", cycles = 2 + rnd.nextInt(3), fx = "heart")) }
            val lie = if (lib.has("rest")) "rest" else if (lib.has("lie_down")) "lie_down" else null
            if (lie != null) opt("lie_here", 10f, lie) { cool("lie_here", t, 25f); listOf(Step.Pose(lie, 10f + rnd.nextFloat() * 15f)) }
            opt("happy", 3f, "happy") { cool("happy", t, 25f); listOf(Step.Pose("happy", cycles = 2, fx = "heart")) }
            opt("vocal", 2f * p.vocal, p.voice) { cool("vocal", t, 150f); listOf(Step.Pose(p.voice, cycles = 1, sound = p.voice)) }
            opt("play_here", 2.5f * p.play, "play") { cool("play_here", t, 40f); listOf(Step.Pose("play", cycles = 2, fx = "note")) }
            if (sad) opt("sad", 8f, "sad") { cool("sad", t, 30f); listOf(Step.Pose("sad", cycles = 2, sound = "whine")) }
            return pickOption(opts)
        }
        val home = pl.home
        val distHome = kotlin.math.abs(c.x - home.x) / c.win + kotlin.math.abs(c.z - home.z) / max(1e-3f, c.depthRate)
        // looks around / sniffs where it arrives (no dedicated sniff/look artwork yet: it stands and breathes)
        val look = { if (lib.has("curious") && rnd.nextFloat() < 0.6f) Step.Pose("curious", cycles = 1) else Step.Pose("idle", 2f + rnd.nextFloat() * 3f) }

        // short walk around its own area (a dog doesn't cross the whole screen without a reason)
        opt("wander", 12f * p.walk * (0.5f + 0.5f * A), "walk") {
            listOf(Step.Move(pickX(c, c.win * 0.4f, c.win * 1.3f), pickZ(c, c.depthRate * 1.5f)), Step.Pose("idle", idleSec()))
        }
        // goes to check a spot further away, sniffs, looks around, then usually comes back home
        opt("explore", 4f * p.explore * energyF * A, "walk") {
            cool("explore", t, 35f)
            val far = pickX(c, c.win * 1.5f, c.win * 3.5f)
            // any height of the screen (a calm pet stays closer to where it is)
            val l = mutableListOf<Step>(Step.Move(far, if (A >= 0.9f) rnd.nextFloat() else pickZ(c, c.depthRate * 2f)), look())
            if (lib.has(p.voice) && rnd.nextFloat() < 0.2f * p.vocal) l.add(Step.Pose(p.voice, cycles = 1, sound = p.voice))
            if (rnd.nextFloat() < 0.6f) { l.add(Step.Move(home.x + (rnd.nextFloat() - 0.5f) * c.win, home.z)); l.add(Step.Pose("idle", idleSec())) }
            l
        }
        // back to its own corner when it has wandered off
        opt("go_home", (distHome - 1.5f).coerceIn(0f, 4f) * 4f, "walk") {
            listOf(Step.Move(home.x, home.z), Step.Pose("idle", idleSec()))
        }
        // comes to you (bottom of the screen) and stays there a moment
        opt("come_to_user", 3f * (if (mood == Mood.HAPPY) 2.5f else 1f), "walk") {
            cool("come_to_user", t, 60f)
            listOf(Step.Move(pl.userX, 0f), Step.Pose(if (lib.has("tail_wag")) "tail_wag" else "idle", cycles = 3),
                Step.Pose("idle", 2f + rnd.nextFloat() * 3f))
        }
        opt("zoomies", 2f * p.run * energyF * A * A, "run") {
            cool("zoomies", t, 90f)
            val a = pickX(c, c.win * 2f)
            listOf(Step.Move(a, c.z, "run"), Step.Move(pickX(c.copyAt(a), c.win * 1.2f), c.z, "run"),
                Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1, sound = "pant"))
        }
        if (lib.resolve("walk", Dir.N) != null && lib.resolve("walk", Dir.S) != null)
            opt("stroll", 3f * p.stroll, "walk") {
                cool("stroll", t, 50f)
                val back = (c.z + (1f + rnd.nextFloat() * 1.5f) * c.depthRate).coerceAtMost(1f)
                val gait = if (rnd.nextFloat() < 0.4f * p.run && lib.resolve("run", Dir.S) != null) "run" else "walk"
                listOf(Step.Move(c.x, back), look(), Step.Move(c.x, c.z, gait), Step.Pose("idle", idleSec()))
            }
        opt("idle", 30f * p.idle * Q, "idle") { listOf(Step.Pose("idle", idleSec())) }
        // plays where its toy is
        opt("play", (if (bored) 10f else 4f) * p.play * energyF * A, "play") {
            cool("play", t, 60f)
            listOf(Step.Move(pl.toy.x, pl.toy.z), Step.Pose("play", cycles = 2, fx = "note"), Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1))
        }
        opt("happy", 2f * (n.happiness / 60f).coerceIn(0.3f, 1.5f), "happy") { cool("happy", t, 20f); listOf(Step.Pose("happy", cycles = 2, fx = "heart")) }
        opt("vocal", 2f * p.vocal, p.voice) { cool("vocal", t, 150f); listOf(Step.Pose(p.voice, cycles = 1, sound = p.voice)) }
        // drinks at its water bowl, more often after running or playing
        opt("drink", 2.5f * p.drink * (if (n.energy < 60f) 1.5f else 1f), "drink") {
            cool("drink", t, 150f); listOf(Step.Move(pl.water.x, pl.water.z), Step.Pose("drink", cycles = 2, sound = "drink"), Step.Pose("idle", 1.5f))
        }
        if (c.gravity) opt("jump", 1f * p.jump * energyF * A, "jump") {
            cool("jump", t, 60f); listOf(Step.Jump(0.4f + rnd.nextFloat() * 0.5f, 0.3f + rnd.nextFloat() * 0.2f), Step.Pose("idle", 1.5f))
        }
        if (c.gravity) opt("hop", 1.5f * p.jump * energyF * A, "jump") {
            cool("hop", t, 50f)
            val dx = (0.5f + rnd.nextFloat() * 0.6f) * c.win * (if (rnd.nextBoolean()) 1 else -1)
            val tx = (c.x + dx).coerceIn(c.minX, c.maxX)
            listOf(Step.Hop(tx, pickZ(c, 0.1f), 0.3f + rnd.nextFloat() * 0.25f), Step.Pose("idle", 1.5f + rnd.nextFloat()))
        }
        if (c.canClimb) opt("climb", 0.8f * p.climb * energyF * A, "climb", "run") {
            cool("climb", t, 180f)
            val side = if (c.x - c.minX < c.maxX - c.x) c.minX else c.maxX      // the nearest wall
            listOf(Step.Move(side, c.z), Step.Climb())
        }
        // ---- combined behaviours built from its real animations
        // greets you: runs to the bottom of the screen, jumps with joy
        opt("greet", 3f * A * A * (if (mood == Mood.HAPPY) 2f else 1f), "run", "jump") {
            cool("greet", t, 70f)
            val l = mutableListOf<Step>(Step.Move(pl.userX, 0f, "run"), Step.Pose(if (lib.has("excited")) "excited" else if (lib.has("happy")) "happy" else "idle", cycles = 2, fx = "heart"))
            if (c.gravity) l.add(Step.Jump(0f, 0.35f))
            l.add(Step.Pose("idle", 2f)); l
        }
        // fetch-like game: runs to its toy, plays with it, runs back to you
        opt("fetch", 3f * p.play * energyF * A * A, "run", "play") {
            cool("fetch", t, 80f)
            listOf(Step.Pose(if (lib.has("excited")) "excited" else "idle", cycles = 1), Step.Move(pl.toy.x, pl.toy.z, "run"), Step.Pose("play", cycles = 1, fx = "note"), Step.Move(pl.userX, 0f, "run"),
                Step.Pose(if (lib.has("tail_wag")) "tail_wag" else if (lib.has("happy")) "happy" else "idle", cycles = 2), Step.Pose("idle", 1.5f))
        }
        // playful bouncing: a few hops back and forth
        if (c.gravity) opt("bounce", 2.5f * p.jump * energyF * A * A * (if (mood == Mood.PLAYFUL) 2f else 1f), "jump") {
            cool("bounce", t, 60f)
            val d = c.win * (0.45f + rnd.nextFloat() * 0.3f); val s0 = if (rnd.nextBoolean()) 1f else -1f
            val x1 = (c.x + s0 * d).coerceIn(c.minX, c.maxX); val x2 = (x1 - s0 * d * 0.8f).coerceIn(c.minX, c.maxX)
            listOf(Step.Hop(x1, c.z, 0.28f), Step.Pose("idle", 0.4f), Step.Hop(x2, c.z, 0.32f), Step.Pose("idle", 0.4f),
                Step.Hop((x2 + s0 * d * 0.6f).coerceIn(c.minX, c.maxX), c.z, 0.25f), Step.Pose(if (lib.has("happy")) "happy" else "idle", cycles = 1))
        }
        // patrol: a long tour of its territory, then back home
        opt("patrol", 2.5f * p.explore * energyF * A * A, "walk") {
            cool("patrol", t, 120f)
            val far = if (c.x - c.minX < c.maxX - c.x) c.maxX - c.win * 0.3f else c.minX + c.win * 0.3f
            val up = if (A >= 0.9f) 0.5f + rnd.nextFloat() * 0.5f else (c.z + c.depthRate * 2f).coerceAtMost(1f)   // up the screen
            listOf(Step.Move(far, c.z), look(), Step.Move(far, up), look(), Step.Move((c.minX + c.maxX) / 2f, up), Step.Pose("idle", 1.5f),
                Step.Move(home.x, home.z), Step.Pose("idle", 2f))
        }
        // rests and sleeps in its bed corner
        val restAction = if (lib.has("rest")) "rest" else if (lib.has("lie_down")) "lie_down" else null
        if (restAction != null) opt("rest", (if (sleepy) 16f else 7f) * p.rest * Q, "walk") {
            cool("rest", t, 45f); listOf(Step.Move(pl.bed.x, pl.bed.z)) + circle(c, pl.bed) + Step.Pose(restAction, 12f + rnd.nextFloat() * 18f)
        }
        opt("sleep", (if (tired) 60f else if (sleepy) 8f else 1f) * p.sleep, "sleep", "walk") {
            cool("sleep", t, 90f); listOf(Step.Move(pl.bed.x, pl.bed.z)) + circle(c, pl.bed) + Step.Sleep(20f + rnd.nextFloat() * 25f)
        }
        // hungry: goes to its bowl and asks
        if (hungry && t - lastFoodRequest > 75f) opt("ask_food", 30f, "sad") {
            lastFoodRequest = t; listOf(Step.Move(pl.bowl.x, pl.bowl.z), Step.Pose("sad", cycles = 2, sound = "whine", fx = "food"))
        }
        if (sad) opt("sad", 12f, "sad") { cool("sad", t, 30f); listOf(Step.Pose("sad", cycles = 2, sound = "whine")) }
        for ((action, w) in p.signature) if (action != p.voice) opt("sig_$action", 6f * w, action) {
            cool("sig_$action", t, 20f); listOf(Step.Pose(action, cycles = 2))
        }

        if (tired) for (i in opts.indices) { val o = opts[i]; if (o.first !in CALM) opts[i] = Triple(o.first, o.second * 0.2f, o.third) }
        return pickOption(opts)
    }

    private fun pickOption(opts: List<Triple<String, Float, () -> List<Step>>>): List<Step> {
        if (opts.isEmpty()) return listOf(Step.Pose("idle", 2f))
        val total = opts.sumOf { it.second.toDouble() }.toFloat()
        var r = rnd.nextFloat() * total
        var chosen = opts.last()
        for (o in opts) { r -= o.second; if (r <= 0f) { chosen = o; break } }
        lastChoice = chosen.first
        history.addLast(chosen.first); while (history.size > 4) history.removeFirst()
        return chosen.third()
    }

    companion object { private val CALM = setOf("sleep", "rest", "ask_food", "sad", "idle") }

    private fun BrainContext.copyAt(nx: Float) = BrainContext(time, needs, nx, minX, maxX, win, others, canClimb, gravity, restX, z, depthRate, activity, places)
}

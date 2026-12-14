package com.kadaliao.kaixinguo.model

import dev.openhongguo.Danmaku
import org.json.JSONArray
import org.json.JSONObject

/** Comment is a line a viewer wrote at a moment of an episode, `ms` from its start: it flies across the video then. */
data class Comment(val text: String, val ms: Long)

/** The comment as it flies, on one line; null when it says nothing. */
internal fun comment(d: Danmaku): Comment? {
    val text = d.text.replace(Regex("\\s+"), " ").trim()
    return if (text.isEmpty()) null else Comment(text, d.offsetMs)
}

/**
 * DanmakuSettings is how comments look and which of them fly, as the viewer
 * set. Until they do, comments are of a modest size, light and see-through,
 * so they sit over the video without hiding it, and all of them fly. Light
 * rather than thinner, and no more see-through than this, so they still
 * read over snow or a white wall.
 */
data class DanmakuSettings(
    /** The size of the letters, in sp. */
    val size: Int = 14,
    /** The weight of the letters, as fonts count it: 400 is regular. */
    val weight: Int = 300,
    /** How opaque the letters are, in percent. */
    val opacity: Int = 70,
    /** Whether the same words said again within [MERGE_MS] fly once, with how many said them. */
    val merge: Boolean = false,
    /** Words that keep a comment with any of them from flying. */
    val blocked: List<String> = emptyList(),
) {
    /**
     * The comments of an episode that fly: those without a blocked word,
     * capitals or not; and, merged, the first of those saying the same
     * within [MERGE_MS] for all of them, as "哈哈 ×3". Words are blocked
     * first, so none counts towards a comment that flies.
     */
    fun flying(comments: List<Comment>): List<Comment> {
        val kept = if (blocked.isEmpty()) comments else comments.filter { c -> blocked.none { c.text.contains(it, ignoreCase = true) } }
        if (!merge) return kept
        val firsts = ArrayList<Comment>()
        val counts = ArrayList<Int>()
        val last = HashMap<String, Int>() // where the last to fly of each text is among the firsts
        for (c in kept.sortedBy { it.ms }) {
            val i = last[c.text]
            if (i != null && c.ms - firsts[i].ms < MERGE_MS) {
                counts[i]++
            } else {
                last[c.text] = firsts.size
                firsts += c
                counts += 1
            }
        }
        return firsts.mapIndexed { i, c -> if (counts[i] > 1) c.copy(text = "${c.text} ×${counts[i]}") else c }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("size", size)
        .put("weight", weight)
        .put("opacity", opacity)
        .put("merge", merge)
        .put("blocked", JSONArray(blocked))

    companion object {
        /** The sizes, weights and opacities the player offers. */
        val sizes = listOf(12, 14, 16, 18, 20, 22, 24)
        val weights = listOf(300, 400, 700)
        val opacities = listOf(30, 40, 50, 60, 70, 80, 90, 100)

        /** The words in what the viewer typed to block, apart by spaces or commas, each once. */
        fun words(text: String): List<String> = text.split(Regex("[\\s,，、]+")).filter { it.isNotEmpty() }.distinct()

        /** The settings saved; what is missing, or no longer offered, as it was before the viewer set it. */
        fun fromJson(o: JSONObject): DanmakuSettings {
            val d = DanmakuSettings()
            val blocked = o.optJSONArray("blocked")
            return DanmakuSettings(
                size = o.optInt("size").takeIf { it in sizes } ?: d.size,
                weight = o.optInt("weight").takeIf { it in weights } ?: d.weight,
                opacity = o.optInt("opacity").takeIf { it in opacities } ?: d.opacity,
                merge = o.optBoolean("merge", d.merge),
                blocked = (0 until (blocked?.length() ?: 0)).mapNotNull { blocked?.optString(it)?.ifEmpty { null } },
            )
        }
    }
}

/**
 * How long after a comment the same words count as said along with it, in
 * ms: about as long as a comment is on the screen, so that merged, the same
 * words are seldom on it twice.
 */
const val MERGE_MS = 10_000L

/** How long a comment takes to cross the screen at normal speed, in ms of the episode. */
const val CROSSING_MS = 7000L

/** How many lanes the comments fly in, down from the top of the video. */
private const val LANE_COUNT = 4

/** The room between one comment and the next in a lane, in ems. */
private const val GAP = 2f

/** How long a comment may wait for a lane, in ms, before it is dropped. */
private const val MAX_WAIT_MS = 1500L

/** How far a comment comes in past the right edge as it fades in, in ems. */
private const val FADE_IN = 1f

/** How far it has still to go off the left edge when it starts to fade out, in ems. */
private const val FADE_OUT = 2.5f

/**
 * About how wide the text is, in ems, erring wide: Chinese and the like an
 * em a letter, emoji a little more, and the rest, Latin and digits among
 * them, six tenths.
 */
internal fun ems(text: String): Float {
    var w = 0f
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        w += when {
            c < 0x1100 -> 0.6f
            c > 0xFFFF -> 1.2f
            else -> 1f
        }
        i += Character.charCount(c)
    }
    return w
}

/**
 * Flight is a comment on its way across the screen: its lane, from the top;
 * its width in ems; and when, in ms of the episode, it comes in at the right
 * edge and has gone past the left.
 */
class Flight(val comment: Comment, val lane: Int, val width: Float, val enter: Long, val leave: Long)

/**
 * Lanes is where an episode's comments fly over a screen `screen` ems wide,
 * the em being the comments' font size, so nothing need be measured to lay
 * them out. All cross in the same time, so none catches up with the one
 * ahead of it in its lane: each comes in at its moment in the topmost lane
 * the one ahead has cleared, else waits for the first to clear; one that
 * would wait longer than [MAX_WAIT_MS], as too many come at once, is dropped.
 * Where each is follows from the episode's time alone, so the comments stop
 * as the video pauses and keep to it as it moves on or back, faster or slower.
 */
class Lanes(comments: List<Comment>, val screen: Float, lanes: Int = LANE_COUNT, speed: Float = 1f) {
    val crossingMs = CROSSING_MS / speed

    /** The comments that fly, in the order they come in. */
    val flights: List<Flight>

    init {
        val out = ArrayList<Flight>()
        if (screen > 0 && lanes > 0) {
            val clear = LongArray(lanes) { Long.MIN_VALUE } // when each lane can take the next comment
            for (c in comments.sortedBy { it.ms }) {
                var lane = 0
                for (l in 1 until lanes) if (maxOf(clear[l], c.ms) < maxOf(clear[lane], c.ms)) lane = l
                val enter = maxOf(clear[lane], c.ms)
                if (enter - c.ms > MAX_WAIT_MS) continue
                val w = ems(c.text)
                clear[lane] = enter + crossing(w + GAP)
                out += Flight(c, lane, w, enter, enter + crossing(screen + w + GAP))
            }
        }
        flights = out
    }

    /** How long a comment takes to move so many ems, in ms. */
    private fun crossing(ems: Float): Long = (ems * crossingMs / screen).toLong()

    /**
     * Calls `each` with the index of each comment on the screen `ms` into the
     * episode, and how far its left edge is from the screen's, in ems.
     */
    inline fun at(ms: Long, each: (Int, Float) -> Unit) {
        for (i in flights.indices) {
            val f = flights[i]
            if (ms < f.enter || ms >= f.leave) continue
            each(i, screen - (ms - f.enter) * screen / crossingMs)
        }
    }

    /**
     * How much of the comment shows with its left edge `x` ems from the
     * screen's, 0 to 1: it fades in over its first em past the right edge,
     * and out as its end nears the left edge, gone just as the last of it
     * is. It goes by where the comment is rather than by time, so a fade
     * takes the same stretch of screen on a phone as on a wide tablet, and
     * the room behind a comment, after it is off the screen, takes no part.
     */
    fun alpha(f: Flight, x: Float): Float =
        minOf((screen - x) / FADE_IN, (x + f.width) / FADE_OUT).coerceIn(0f, 1f)
}

package com.halty.gramalyzerbot.views;

/**
 * What one reading says about a post's reach. Only {@code views} is always there; the web preview has no forwards or
 * comment counts, and Telegram's full API leaves out counters a post doesn't have (no comments without a discussion group).
 */
public record ViewCounters(int views, Integer forwards, Integer replies, Integer reactions) {

    public static ViewCounters views(int views) { return new ViewCounters(views, null, null, null); }

    /** The larger of two readings of the same post, item by item (an album's items each have their own counters). */
    public ViewCounters max(ViewCounters o) {
        return new ViewCounters(Math.max(views, o.views), max(forwards, o.forwards), max(replies, o.replies), max(reactions, o.reactions));
    }

    private static Integer max(Integer a, Integer b) { return a == null ? b : b == null ? a : Integer.valueOf(Math.max(a, b)); }
}

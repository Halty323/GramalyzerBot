package com.halty.gramalyzerbot.tracking;

import com.halty.gramalyzerbot.tracking.PreviewParser.PreviewPost;

import java.util.List;

/** A public channel's web preview was just read: its posts, with views, for anyone who keeps them elsewhere. */
public record PreviewRead(String username, List<PreviewPost> posts) {}

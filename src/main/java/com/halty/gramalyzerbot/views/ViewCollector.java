package com.halty.gramalyzerbot.views;

import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.ChannelRepository;
import com.halty.gramalyzerbot.post.PostRepository;
import com.halty.gramalyzerbot.tracking.PreviewClient;
import com.halty.gramalyzerbot.tracking.PreviewParser;
import com.halty.gramalyzerbot.tracking.PreviewParser.PreviewPost;
import com.halty.gramalyzerbot.tracking.PreviewRead;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Keeps the view counts of every own channel's posts up to date, whatever kind of channel it is. Sources, best first:
 * <ol>
 *   <li>{@code telegram}: Telegram's full API through the views reader ({@link MtprotoViews}): exact views, forwards
 *       and comments of any post, public or private channel, as long as the bot is in it;</li>
 *   <li>{@code preview}: the public web preview (t.me/s/name), for public channels, about 20 posts a page and
 *       rounded ("1.2K") above a thousand;</li>
 *   <li>{@code none}: a private channel while the reader isn't set up. Its views stay unknown and every statistic
 *       falls back to reactions and comments.</li>
 * </ol>
 * Views keep growing for weeks, so besides the 1, 6 and 24 hour marks ({@link Scope#DUE}) the last month is re-read
 * regularly ({@link Scope#RECENT}) and every stored post now and then ({@link Scope#FULL}).
 */
@Service
@Slf4j
public class ViewCollector {

    public enum Scope {
        /** Posts under a day old, for the view-speed marks. */
        DUE(Duration.ofHours(25), 200, 2),
        /** The last 30 days. */
        RECENT(Duration.ofDays(30), 500, 4),
        /** Every stored post (the preview only reaches back so far). */
        FULL(Duration.ofDays(3650), 5000, 10);

        final Duration age;
        final int maxPosts;
        final int previewPages;

        Scope(Duration age, int maxPosts, int previewPages) {
            this.age = age;
            this.maxPosts = maxPosts;
            this.previewPages = previewPages;
        }
    }

    /** @param source telegram, preview or none; @param read posts that got a reading */
    public record Outcome(String source, int read) {}

    private final MtprotoViews mtproto;
    private final PreviewClient client;
    private final ViewSpeedService speed;
    private final PostRepository posts;
    private final ChannelRepository channels;
    private final Duration pagePause;

    public ViewCollector(MtprotoViews mtproto, PreviewClient client, ViewSpeedService speed, PostRepository posts,
                         ChannelRepository channels, @Value("${gramalyzer.views.page-pause:PT1.5S}") Duration pagePause) {
        this.mtproto = mtproto;
        this.client = client;
        this.speed = speed;
        this.posts = posts;
        this.channels = channels;
        this.pagePause = pagePause;
    }

    /** Reads the views of the channel's posts within {@code scope}, from the best source that works. */
    public Outcome collect(Channel ch, Scope scope, Instant now) {
        List<Integer> ids = posts.messageIdsSince(ch.getId(), now.minus(scope.age), PageRequest.of(0, scope.maxPosts));
        if (ids.isEmpty()) return new Outcome(ch.getViewsSource(), 0);
        Outcome out = null;
        if (mtproto.enabled()) {
            try {
                MtprotoViews.Result r = mtproto.read(ch.getTelegramChatId(), ch.getUsername(), ids);
                speed.recordCounters(ch, r.posts(), Instant.now());
                out = new Outcome("telegram", r.posts().size());
            } catch (MtprotoViews.Unavailable e) {
                if (e.failure != MtprotoViews.Failure.OFF && e.failure != MtprotoViews.Failure.NOT_READY)
                    log.info("Views reader couldn't read channel {}: {} {}", ch.getId(), e.failure, e.getMessage());
            }
        }
        if (out == null && hasUsername(ch)) out = fromPreview(ch, ids, scope.previewPages);
        if (out == null) out = new Outcome(ch.getViewsSource() == null ? "none" : ch.getViewsSource(), 0);
        if (out.read() > 0 || ch.getViewsSource() == null || !out.source().equals(ch.getViewsSource())) {
            channels.markViews(ch.getId(), out.source(), now, scope == Scope.FULL ? now : null);
            ch.setViewsSource(out.source());
            ch.setViewsCheckedAt(now);
            if (scope == Scope.FULL) ch.setViewsFullAt(now);
        }
        return out;
    }

    /**
     * The newest page, then older pages ({@code ?before=}) while some wanted post is older than what was seen, up to
     * {@code maxPages}. Null when the page can't be read at all (not public any more, network trouble).
     */
    private Outcome fromPreview(Channel ch, List<Integer> wanted, int maxPages) {
        String username = ch.getUsername().replaceFirst("^@", "");
        int lowestWanted = Collections.min(wanted);
        Map<Integer, ViewCounters> seen = new HashMap<>();
        Integer before = null;
        boolean any = false;
        for (int page = 0; page < maxPages; page++) {
            Optional<PreviewParser.Preview> p;
            try {
                if (page > 0) Thread.sleep(pagePause.toMillis()); // t.me is a public website, not an API
                PreviewClient.Page html = client.preview(username, before);
                if (html.status() != 200) break;
                p = PreviewParser.preview(html.html(), username);
            } catch (IOException e) {
                log.debug("Preview of @{} unavailable: {}", username, e.getMessage());
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (p.isEmpty() || p.get().seen().isEmpty()) break;
            any = true;
            for (PreviewPost pp : p.get().posts()) if (pp.views() != null) seen.put(pp.messageId(), ViewCounters.views(pp.views()));
            int lowest = Collections.min(p.get().seen());
            if (lowest <= lowestWanted || (before != null && lowest >= before)) break;
            before = lowest;
        }
        if (!any) return null;
        seen.keySet().retainAll(new HashSet<>(wanted));
        speed.recordCounters(ch, seen, Instant.now());
        return new Outcome("preview", seen.size());
    }

    /** Every read of a public page (the feed, the watchlist, a refresh) also updates the own channel's posts. */
    @EventListener
    public void onPreview(PreviewRead e) {
        if (e.username() == null || e.posts().isEmpty()) return;
        for (Channel ch : channels.findAllByUsernameIgnoreCaseAndDemoFalse(e.username().replaceFirst("^@", ""))) {
            try {
                speed.record(ch, e.posts(), Instant.now());
                if (ch.getViewsSource() == null || "none".equals(ch.getViewsSource())) channels.markViews(ch.getId(), "preview", Instant.now(), null);
            } catch (RuntimeException ex) {
                log.warn("Keeping views of @{} failed: {}", e.username(), ex.toString());
            }
        }
    }

    private static boolean hasUsername(Channel ch) { return ch.getUsername() != null && !ch.getUsername().isBlank(); }
}

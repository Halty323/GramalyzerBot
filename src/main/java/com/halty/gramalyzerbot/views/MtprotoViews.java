package com.halty.gramalyzerbot.views;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Exact view counts from Telegram's full API, through the views reader ({@code views-reader/} in this repo, the
 * {@code views} service in compose.yaml). The Bot API has no views, but a bot signed in over MTProto with its own token
 * gets every post's views, forwards and comments, in private channels too, as long as it is in the channel. A person's
 * own account can be added there to read channels the bot isn't in.
 * <p>
 * Off when {@code gramalyzer.views.reader-url} is empty. When the reader isn't set up (no API ID) or can't reach a
 * channel, {@link #read} says so and the caller falls back to the public web preview.
 */
@Component
@Slf4j
public class MtprotoViews {

    /** The reader's answer for one channel. {@code via}: bot or user, whichever could read it. */
    public record Result(Map<Integer, ViewCounters> posts, Set<Integer> missing, String via) {}

    /** Why nothing came back: the reader is off or not set up, can't see the channel, or failed this time. */
    public enum Failure { OFF, NOT_READY, NO_ACCESS, ERROR }

    public record Status(boolean enabled, boolean ready, String bot, String user, String reason) {}

    public static final class Unavailable extends Exception {
        public final Failure failure;
        Unavailable(Failure failure, String message) { super(message); this.failure = failure; }
    }

    private static final Duration STATUS_TTL = Duration.ofMinutes(5);

    private final String url;
    private final String secret;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private volatile Status status;
    private volatile Instant statusAt = Instant.EPOCH;

    public MtprotoViews(@Value("${gramalyzer.views.reader-url:}") String url, @Value("${gramalyzer.views.reader-secret:}") String secret,
                        ObjectMapper json) {
        this.url = url == null ? "" : url.strip().replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
        this.json = json;
    }

    public boolean enabled() { return !url.isEmpty(); }

    /** Whether the reader is up and signed in; asked at most every five minutes. */
    public Status status() {
        if (!enabled()) return new Status(false, false, null, null, "off");
        Status s = status;
        if (s != null && statusAt.isAfter(Instant.now().minus(STATUS_TTL))) return s;
        try {
            HttpResponse<String> res = http.send(request("/health").GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode n = json.readTree(res.body());
            s = new Status(true, n.path("ready").asBoolean(false), text(n, "bot"), text(n, "user"), text(n, "reason"));
        } catch (IOException e) {
            s = new Status(true, false, null, null, "the views reader can't be reached: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Status(true, false, null, null, "interrupted");
        }
        status = s;
        statusAt = Instant.now();
        return s;
    }

    /**
     * Counters of the given messages of one channel. {@code username} lets a person's account read a public channel the
     * bot isn't in; either may be null, not both.
     */
    public Result read(Long chatId, String username, Collection<Integer> messageIds) throws Unavailable {
        if (!enabled()) throw new Unavailable(Failure.OFF, "off");
        if (messageIds.isEmpty()) return new Result(Map.of(), Set.of(), null);
        ObjectNode body = json.createObjectNode();
        if (chatId != null) body.put("chatId", chatId);
        if (username != null && !username.isBlank()) body.put("username", username.replaceFirst("^@", ""));
        body.putPOJO("messageIds", new TreeSet<>(messageIds));
        try {
            HttpResponse<String> res = http.send(request("/views").timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode n = json.readTree(res.body());
            if (res.statusCode() == 503) { statusAt = Instant.EPOCH; throw new Unavailable(Failure.NOT_READY, text(n, "reason")); }
            if (res.statusCode() == 403) throw new Unavailable(Failure.NO_ACCESS, text(n, "reason"));
            if (res.statusCode() != 200) throw new Unavailable(Failure.ERROR, res.statusCode() + " " + text(n, "error"));
            Map<Integer, ViewCounters> posts = new HashMap<>();
            n.path("posts").fields().forEachRemaining(e -> {
                JsonNode c = e.getValue();
                if (!c.path("views").isNumber()) return; // a message without a view counter (a service message)
                posts.put(Integer.parseInt(e.getKey()), new ViewCounters(c.path("views").asInt(), num(c, "forwards"), num(c, "replies"), num(c, "reactions")));
            });
            Set<Integer> missing = new HashSet<>();
            n.path("missing").forEach(m -> missing.add(m.asInt()));
            return new Result(posts, missing, text(n, "via"));
        } catch (IOException e) {
            throw new Unavailable(Failure.ERROR, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Failure.ERROR, "interrupted");
        }
    }

    /**
     * A small picture of one message (a photo's ~320px size, a video's thumbnail), for post lists; empty when the
     * reader is off, can't see the channel or the message has no picture.
     */
    public Optional<byte[]> thumb(Long chatId, String username, long messageId) {
        if (!enabled()) return Optional.empty();
        ObjectNode body = json.createObjectNode();
        if (chatId != null) body.put("chatId", chatId);
        if (username != null && !username.isBlank()) body.put("username", username.replaceFirst("^@", ""));
        body.put("messageId", messageId);
        try {
            HttpResponse<byte[]> res = http.send(request("/thumb").timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            return res.statusCode() == 200 && res.body().length > 0 ? Optional.of(res.body()) : Optional.empty();
        } catch (IOException e) {
            log.debug("No picture of message {} from the views reader: {}", messageId, e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(10));
        if (!secret.isEmpty()) b.header("X-Reader-Secret", secret);
        return b;
    }

    private static String text(JsonNode n, String field) { return n.path(field).isTextual() ? n.path(field).asText() : null; }

    private static Integer num(JsonNode n, String field) { return n.path(field).isNumber() ? n.path(field).asInt() : null; }
}

package com.halty.gramalyzerbot.views;

import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.ChannelService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Keeps every own channel's views current (see {@link ViewCollector} for where they come from):
 * <ul>
 *   <li>every 10 minutes, channels with a post just past its 1, 6 or 24 hour mark, so each mark is caught close to it;</li>
 *   <li>every hour, the last 30 days of every channel, since views keep growing for weeks;</li>
 *   <li>once a day (a week for public pages, which only reach back so far), every stored post.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "gramalyzer.tracking.refresh-enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class ViewSpeedJobs {

    private final ChannelService channels;
    private final ViewSpeedService speed;
    private final ViewCollector collector;
    private final Duration fullEvery;

    public ViewSpeedJobs(ChannelService channels, ViewSpeedService speed, ViewCollector collector,
                         @Value("${gramalyzer.views.full-every:P1D}") Duration fullEvery) {
        this.channels = channels;
        this.speed = speed;
        this.collector = collector;
        this.fullEvery = fullEvery;
    }

    @Scheduled(fixedDelayString = "${gramalyzer.views.check-every:PT10M}", initialDelayString = "PT2M")
    public void readDue() {
        Instant now = Instant.now();
        for (Channel ch : channels.trackable()) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                if (speed.due(ch, now)) collector.collect(ch, ViewCollector.Scope.DUE, now);
            } catch (RuntimeException e) {
                log.warn("Reading views of channel {} failed: {}", ch.getId(), e.toString());
            }
        }
    }

    @Scheduled(fixedDelayString = "${gramalyzer.views.refresh-every:PT1H}", initialDelayString = "PT3M")
    public void readAll() {
        Instant now = Instant.now();
        for (Channel ch : channels.trackable()) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                Duration every = "preview".equals(ch.getViewsSource()) ? fullEvery.multipliedBy(7) : fullEvery;
                boolean full = ch.getViewsFullAt() == null || ch.getViewsFullAt().isBefore(now.minus(every));
                collector.collect(ch, full ? ViewCollector.Scope.FULL : ViewCollector.Scope.RECENT, now);
            } catch (RuntimeException e) {
                log.warn("Reading views of channel {} failed: {}", ch.getId(), e.toString());
            }
        }
    }
}

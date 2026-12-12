package com.halty.gramalyzerbot.crm;

import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.SubscriberService;
import com.halty.gramalyzerbot.post.AnalysisService;
import com.halty.gramalyzerbot.views.PostViews;
import com.halty.gramalyzerbot.workspace.Models;
import com.halty.gramalyzerbot.workspace.WorkspaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

/** Answers "what does the analysis say about this CRM channel?" for the website. */
@Service
@RequiredArgsConstructor
public class InsightsService {

    private final WorkspaceService workspace;
    private final CrmBridge bridge;
    private final CrmDemoData demoData;
    private final AnalysisService analysis;
    private final SubscriberService subscribers;
    private final PostViews views;

    /** @throws WorkspaceService.Problem (404) when the CRM has no such channel */
    public Insights forChannel(String workspaceChannelId) {
        Models.Channel crm = workspace.channel(workspaceChannelId);
        Optional<Channel> found = analyticsChannel(crm);
        if (found.isEmpty()) return Insights.notConnected(crm.id(), crm.timezone());
        Channel ch = found.get();
        return Insights.of(crm.id(), ch, analysis.report(ch), subscribers.growth(ch, 30), views.summary(ch.getTelegramChatId()), Instant.now());
    }

    /** The bot's side of a CRM channel (a sample twin in demo mode); empty when the bot isn't in the channel. */
    public Optional<Channel> analyticsChannel(Models.Channel crm) {
        Optional<Channel> found = bridge.analyticsFor(crm);
        return found.isPresent() ? found : demoData.ensure(crm);
    }
}

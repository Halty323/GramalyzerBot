package com.halty.gramalyzerbot.views;

import com.halty.gramalyzerbot.crm.InsightsService;
import com.halty.gramalyzerbot.workspace.WorkspaceService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * How fast a CRM channel's posts gather views, for the website. {@code id} is the CRM channel id; authentication is
 * handled for all of {@code /api} by {@code WorkspaceAuth}.
 */
@RestController
public class ViewSpeedController {

    private final WorkspaceService workspace;
    private final InsightsService insights;
    private final ViewSpeedService speed;
    private final MtprotoViews mtproto;

    public ViewSpeedController(WorkspaceService workspace, InsightsService insights, ViewSpeedService speed, MtprotoViews mtproto) {
        this.mtproto = mtproto;
        this.workspace = workspace;
        this.insights = insights;
        this.speed = speed;
    }

    /**
     * {@link ViewSpeedService.Report} plus whether the bot is in the channel at all. {@code source}: telegram, preview,
     * demo, none or null (not read yet); {@code reader}: whether the views reader is set up and signed in.
     */
    public record ViewSpeed(boolean connected, boolean available, String source, boolean reader, ViewSpeedService.Pace usual, List<ViewSpeedService.PostSpeed> posts) {}

    @GetMapping("/api/channels/{id}/views")
    public ViewSpeed views(@PathVariable String id) {
        return insights.analyticsChannel(workspace.channel(id))
                .map(ch -> {
                    ViewSpeedService.Report r = speed.report(ch);
                    return new ViewSpeed(true, r.available(), r.source(), mtproto.status().ready(), r.usual(), r.posts());
                })
                .orElse(new ViewSpeed(false, false, null, mtproto.status().ready(), new ViewSpeedService.Pace(null, null, null), List.of()));
    }

    @RestControllerAdvice(assignableTypes = ViewSpeedController.class)
    static class Errors {
        @ExceptionHandler(WorkspaceService.Problem.class)
        ResponseEntity<?> problem(WorkspaceService.Problem e) {
            return ResponseEntity.status(e.status).body(Map.of("error", e.getMessage()));
        }
    }
}

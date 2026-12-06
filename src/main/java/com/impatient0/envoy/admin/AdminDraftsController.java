package com.impatient0.envoy.admin;

import com.impatient0.envoy.mission.DraftResolutionService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Authenticated Admin REST endpoints for inline shadow-draft approval and discard under
 * {@code /admin/api/drafts/**} (ADR 0009 §3).
 */
@RestController
@RequestMapping("/admin/api/drafts")
public class AdminDraftsController {

    public static final String CODE_DRAFT_NOT_FOUND = "draft_not_found";
    public static final String CODE_DRAFT_ALREADY_RESOLVED = "draft_already_resolved";

    private static final Set<String> APPROVE_FIELDS = Set.of("edited_bubbles");

    private final DraftResolutionService draftResolutionService;

    public AdminDraftsController(DraftResolutionService draftResolutionService) {
        this.draftResolutionService = Objects.requireNonNull(
                draftResolutionService, "draftResolutionService must not be null");
    }

    /**
     * Approves a pending shadow draft (with optional edited bubbles) and queues it via
     * {@code tg-cadence} {@code /mcp/dialog} (ADR 0009 §3).
     */
    @PostMapping("/{draftId}/approve")
    public DraftResolutionService.ApproveDraftResult approveDraft(
            @PathVariable("draftId") String draftId,
            @RequestBody(required = false) JsonNode body) {
        List<String> editedBubbles = parseEditedBubbles(body);
        try {
            return draftResolutionService.approveDraft(draftId, editedBubbles);
        } catch (DraftResolutionService.DraftNotFoundException ex) {
            throw new AdminNotFoundException(CODE_DRAFT_NOT_FOUND, ex.getMessage());
        } catch (DraftResolutionService.DraftAlreadyResolvedException ex) {
            throw new AdminConflictException(CODE_DRAFT_ALREADY_RESOLVED, ex.getMessage());
        }
    }

    /**
     * Discards a pending shadow draft without sending anything to Telegram (ADR 0009 §3).
     */
    @DeleteMapping("/{draftId}")
    public DraftResolutionService.DiscardDraftResult discardDraft(
            @PathVariable("draftId") String draftId) {
        try {
            return draftResolutionService.discardDraft(draftId);
        } catch (DraftResolutionService.DraftNotFoundException ex) {
            throw new AdminNotFoundException(CODE_DRAFT_NOT_FOUND, ex.getMessage());
        } catch (DraftResolutionService.DraftAlreadyResolvedException ex) {
            throw new AdminConflictException(CODE_DRAFT_ALREADY_RESOLVED, ex.getMessage());
        }
    }

    private static List<String> parseEditedBubbles(JsonNode body) {
        JsonNode obj = AdminLiveMonitorController.validateOptionalObject(body, APPROVE_FIELDS);
        if (obj == null || !obj.has("edited_bubbles")) {
            return null;
        }
        JsonNode val = obj.get("edited_bubbles");
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isArray()) {
            throw new IllegalArgumentException("edited_bubbles must be an array of strings");
        }
        List<String> bubbles = new ArrayList<>(val.size());
        for (JsonNode item : val) {
            if (item == null || !item.isString()) {
                throw new IllegalArgumentException("edited_bubbles must be an array of strings");
            }
            bubbles.add(item.asString());
        }
        return bubbles;
    }
}

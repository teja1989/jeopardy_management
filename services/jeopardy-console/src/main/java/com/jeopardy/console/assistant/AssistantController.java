package com.jeopardy.console.assistant;

import com.jeopardy.console.assistant.a2ui.A2uiMessage;
import com.jeopardy.console.auth.CurrentUser;
import com.jeopardy.console.auth.SessionToken;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Assistant (spec 005, FR-065): Azure OpenAI with grounded, read-only tools over MongoDB and ClickHouse. Every caller is
 * signed in; ADMIN-only tools are refused for other roles. The Azure key comes from Vault, never from the browser.
 */
@RestController
@RequestMapping("/api/v1/assistant")
public class AssistantController {

    private final AssistantService assistantService;
    public AssistantController(AssistantService assistantService) {
        this.assistantService = assistantService;
    }

    public record ChatRequest(
            String message,
            String activeOrderId,
            List<String> supportedCatalogIds
    ) {}

    public record UserActionRequest(
            A2uiMessage.UserAction userAction,
            List<String> supportedCatalogIds
    ) {}

    @GetMapping("/status")
    public AssistantService.AssistantStatusResponse status() {
        SessionToken.Principal actor = CurrentUser.principal();
        return assistantService.getStatus(actor);
    }

    @PostMapping("/chat")
    public AssistantService.AssistantChatResponse chat(
            @RequestBody ChatRequest request) {
        SessionToken.Principal actor = CurrentUser.principal();
        String msg = request != null ? request.message() : "";
        String activeOrderId = request != null ? request.activeOrderId() : null;
        return assistantService.chat(msg, activeOrderId, actor);
    }

    @PostMapping("/action")
    public AssistantService.AssistantChatResponse userAction(
            @RequestBody UserActionRequest request) {
        SessionToken.Principal actor = CurrentUser.principal();
        A2uiMessage.UserAction ua = request != null ? request.userAction() : null;
        return assistantService.handleUserAction(ua, actor);
    }
}

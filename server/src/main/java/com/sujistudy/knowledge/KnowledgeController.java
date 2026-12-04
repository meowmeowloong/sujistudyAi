package com.sujistudy.knowledge;

import com.sujistudy.auth.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class KnowledgeController {
    private final KnowledgeStateService knowledge;

    public KnowledgeController(KnowledgeStateService knowledge) {
        this.knowledge = knowledge;
    }

    @GetMapping("/api/me/knowledge")
    public KnowledgeView getKnowledge() {
        return knowledge.getKnowledge(UserContext.require());
    }
}

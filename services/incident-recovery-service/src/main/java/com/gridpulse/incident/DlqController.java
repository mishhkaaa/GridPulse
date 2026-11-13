package com.gridpulse.incident;

import com.gridpulse.incident.DlqService.*;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
public class DlqController {
    private final DlqService dlq;

    public DlqController(DlqService dlq) {
        this.dlq = dlq;
    }

    @GetMapping("/dlq")
    public Map<String, List<DlqTopic>> list() {
        return Map.of("items", dlq.list());
    }

    @PostMapping("/dlq/{topic}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Replay replay(@PathVariable String topic, @Valid @RequestBody ReplayRequest body) {
        return dlq.startReplay(topic, body);
    }

    @GetMapping("/replays/{replayId}")
    public Replay replay(@PathVariable UUID replayId) {
        return dlq.getReplay(replayId);
    }
}

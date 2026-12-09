package com.netroute.api;

import com.netroute.api.dto.ApiModels;
import com.netroute.service.NetRouteService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final NetRouteService service;

    public HealthController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping
    public ApiModels.HealthSummary health() {
        return service.health();
    }

    @GetMapping("/history")
    public ApiModels.HealthHistoryView history(
            @RequestParam(defaultValue = "50") int limit) {
        return service.healthHistory(limit);
    }
}

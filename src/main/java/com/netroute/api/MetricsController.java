package com.netroute.api;

import com.netroute.api.dto.ApiModels;
import com.netroute.service.NetRouteService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/metrics")
public class MetricsController {

    private final NetRouteService service;

    public MetricsController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping
    public ApiModels.MetricsView metrics() {
        return service.metrics();
    }

    @GetMapping("/traffic")
    public ApiModels.TrafficView traffic() {
        return service.traffic();
    }

    @GetMapping("/connections")
    public ApiModels.ConnectionsView connections() {
        return service.connections();
    }

    @GetMapping("/latency")
    public ApiModels.LatencyView latency() {
        return service.latency();
    }
}

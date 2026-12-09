package com.netroute.api;

import com.netroute.events.SystemEvent;
import com.netroute.service.NetRouteService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/events")
public class EventController {

    private final NetRouteService service;

    public EventController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping
    public List<SystemEvent> recent(@RequestParam(defaultValue = "100") int limit) {
        return service.getEventLog().recent(limit);
    }
}

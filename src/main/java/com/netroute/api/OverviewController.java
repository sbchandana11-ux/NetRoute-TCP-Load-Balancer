package com.netroute.api;

import com.netroute.api.dto.ApiModels;
import com.netroute.service.NetRouteService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class OverviewController {

    private final NetRouteService service;

    public OverviewController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public ApiModels.Overview overview() {
        return service.overview();
    }
}

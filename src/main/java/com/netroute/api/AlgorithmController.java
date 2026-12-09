package com.netroute.api;

import com.netroute.api.dto.ApiModels;
import com.netroute.service.NetRouteService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/algorithm")
public class AlgorithmController {

    private final NetRouteService service;

    public AlgorithmController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping
    public ApiModels.AlgorithmView get() {
        return service.algorithm();
    }

    @PutMapping
    public ApiModels.AlgorithmView update(@Valid @RequestBody ApiModels.AlgorithmRequest request) {
        return service.setAlgorithm(request.algorithm());
    }
}

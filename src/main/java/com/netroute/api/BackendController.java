package com.netroute.api;

import com.netroute.api.dto.ApiModels;
import com.netroute.service.NetRouteService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api/backends")
public class BackendController {

    private final NetRouteService service;

    public BackendController(NetRouteService service) {
        this.service = service;
    }

    @GetMapping
    public List<ApiModels.BackendView> list() {
        return service.backends();
    }

    @GetMapping("/{id}")
    public ApiModels.BackendView get(@PathVariable String id) {
        return service.backend(id);
    }

    @PostMapping
    public ResponseEntity<ApiModels.BackendView> create(
            @Valid @RequestBody ApiModels.CreateBackendRequest request) {
        ApiModels.BackendView created = service.addBackend(request);
        return ResponseEntity.created(URI.create("/api/backends/" + created.id())).body(created);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        service.removeBackend(id);
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }

    @PutMapping("/{id}/enable")
    public ApiModels.BackendView enable(@PathVariable String id) {
        return service.setBackendEnabled(id, true);
    }

    @PutMapping("/{id}/disable")
    public ApiModels.BackendView disable(@PathVariable String id) {
        return service.setBackendEnabled(id, false);
    }
}

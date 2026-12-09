package com.netroute.api;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Local-only administrative endpoint used by the Windows stop script to request a
 * graceful shutdown. The request is accepted, then the Spring context is closed on a
 * separate thread so the HTTP response can be flushed before Tomcat stops.
 *
 * <p>Only loopback callers are allowed; this is a demo convenience, not a remote
 * administration API.</p>
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final ConfigurableApplicationContext context;

    public AdminController(ConfigurableApplicationContext context) {
        this.context = context;
    }

    @PostMapping("/shutdown")
    public ResponseEntity<Map<String, String>> shutdown(HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Shutdown is only allowed from localhost"));
        }

        Thread shutdownThread = new Thread(() -> {
            try {
                // Let the HTTP response reach the client before the web server stops.
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.info("Graceful shutdown requested through the local admin endpoint");
            int code = SpringApplication.exit(context, () -> 0);
            System.exit(code);
        }, "netroute-shutdown");
        shutdownThread.setDaemon(false);
        shutdownThread.start();

        return ResponseEntity.accepted()
                .body(Map.of("message", "NetRoute is shutting down gracefully"));
    }

    private boolean isLoopback(String address) {
        return "127.0.0.1".equals(address)
                || "::1".equals(address)
                || "0:0:0:0:0:0:0:1".equals(address);
    }
}

package com.netroute;

import com.netroute.config.NetRouteProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * NetRoute entry point.
 *
 * <p>The Spring Boot web application hosts the monitoring dashboard and REST API.
 * The TCP load-balancing engine itself is a plain Java socket server that is started
 * and stopped with the Spring application lifecycle (see
 * {@link com.netroute.proxy.TcpProxyServer}).</p>
 */
@SpringBootApplication
@EnableConfigurationProperties(NetRouteProperties.class)
public class NetRouteApplication {

    public static void main(String[] args) {
        SpringApplication.run(NetRouteApplication.class, args);
    }
}

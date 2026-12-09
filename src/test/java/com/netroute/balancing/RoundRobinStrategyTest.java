package com.netroute.balancing;

import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RoundRobinStrategyTest {

    private BackendServer backend(String id) {
        return new BackendServer(id, id, "127.0.0.1", 9000, 1, true, BackendState.HEALTHY, 20);
    }

    @Test
    void cyclesThroughCandidatesInOrder() {
        RoundRobinStrategy strategy = new RoundRobinStrategy();
        List<BackendServer> candidates = List.of(backend("a"), backend("b"), backend("c"));

        List<String> selected = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            selected.add(strategy.select(candidates).getId());
        }
        assertEquals(List.of("a", "b", "c", "a", "b", "c"), selected);
    }

    @Test
    void returnsNullWhenNoBackendsAreEligible() {
        assertNull(new RoundRobinStrategy().select(List.of()));
        assertNull(new RoundRobinStrategy().select(null));
    }

    @Test
    void adaptsWhenCandidateListShrinks() {
        RoundRobinStrategy strategy = new RoundRobinStrategy();
        List<BackendServer> three = List.of(backend("a"), backend("b"), backend("c"));
        assertEquals("a", strategy.select(three).getId());
        assertEquals("b", strategy.select(three).getId());

        // Backend "a" became unhealthy and was removed from the eligible list.
        List<BackendServer> two = List.of(three.get(1), three.get(2));
        assertEquals("b", strategy.select(two).getId());
        assertEquals("c", strategy.select(two).getId());
    }

    @Test
    void distributesEvenlyUnderConcurrentSelection() {
        RoundRobinStrategy strategy = new RoundRobinStrategy();
        List<BackendServer> candidates = List.of(backend("a"), backend("b"), backend("c"));
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();

        IntStream.range(0, 300).parallel().forEach(i -> {
            BackendServer selected = strategy.select(candidates);
            counts.computeIfAbsent(selected.getId(), key -> new AtomicInteger()).incrementAndGet();
        });

        assertEquals(100, counts.get("a").get());
        assertEquals(100, counts.get("b").get());
        assertEquals(100, counts.get("c").get());
    }
}

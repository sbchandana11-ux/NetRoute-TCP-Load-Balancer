/* NetRoute dashboard — all values come from the live Java REST API. */
(() => {
    "use strict";

    const COLORS = ["#22c55e", "#3b82f6", "#8b5cf6", "#f59e0b", "#ec4899", "#06b6d4", "#f97316", "#84cc16"];
    const POLL_MS = 2000;
    const numberFormat = new Intl.NumberFormat();

    const state = {
        trafficChart: null,
        latencyChart: null,
        pollTimer: null,
        loading: false,
        lastErrorAt: 0,
        lastAlgorithm: null,
        toastTimer: null,
        backends: []
    };

    const $ = (id) => document.getElementById(id);

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    function esc(value) {
        if (value === null || value === undefined) return "";
        return String(value)
            .replaceAll("&", "&amp;")
            .replaceAll("<", "&lt;")
            .replaceAll(">", "&gt;")
            .replaceAll('"', "&quot;")
            .replaceAll("'", "&#39;");
    }

    function num(value) {
        return value === null || value === undefined ? "—" : numberFormat.format(value);
    }

    function formatUptime(seconds) {
        if (seconds === null || seconds === undefined) return "—";
        let remaining = Math.max(0, Math.floor(seconds));
        const days = Math.floor(remaining / 86400);
        remaining %= 86400;
        const hours = Math.floor(remaining / 3600);
        remaining %= 3600;
        const minutes = Math.floor(remaining / 60);
        const secs = remaining % 60;
        if (days > 0) return `${days}d ${hours}h ${minutes}m`;
        if (hours > 0) return `${hours}h ${minutes}m ${secs}s`;
        if (minutes > 0) return `${minutes}m ${secs}s`;
        return `${secs}s`;
    }

    function formatDuration(ms) {
        if (ms === null || ms === undefined) return "—";
        if (ms < 1000) return `${Math.round(ms)} ms`;
        if (ms < 60000) return `${(ms / 1000).toFixed(2)} s`;
        return `${Math.floor(ms / 60000)}m ${Math.round((ms % 60000) / 1000)}s`;
    }

    function formatBytes(bytes) {
        if (!bytes || bytes <= 0) return "0 B";
        const units = ["B", "KB", "MB", "GB", "TB"];
        let value = bytes;
        let index = 0;
        while (value >= 1024 && index < units.length - 1) {
            value /= 1024;
            index++;
        }
        return `${value.toFixed(index === 0 ? 0 : 1)} ${units[index]}`;
    }

    function formatMs(value) {
        if (value === null || value === undefined) return "—";
        if (value <= 0) return "0 ms";
        if (value < 0.01) return "<0.01 ms";
        if (value < 1) return `${value.toFixed(2)} ms`;
        return `${value.toFixed(1)} ms`;
    }

    function formatPercent(value) {
        return value === null || value === undefined ? "—" : `${value.toFixed(1)}%`;
    }

    function formatTime(epochMs) {
        if (!epochMs || epochMs <= 0) return "—";
        return new Date(epochMs).toLocaleTimeString([], { hour12: false });
    }

    function formatDateTime(epochMs) {
        if (!epochMs || epochMs <= 0) return "—";
        return new Date(epochMs).toLocaleString([], { hour12: false });
    }

    function stateLabel(value) {
        switch (value) {
            case "HEALTHY": return "Healthy";
            case "UNHEALTHY": return "Unhealthy";
            case "RECOVERING": return "Recovering";
            case "DISABLED": return "Disabled";
            default: return value || "Unknown";
        }
    }

    function pillClass(value) {
        switch (value) {
            case "HEALTHY":
            case "RUNNING":
                return "pill-healthy";
            case "UNHEALTHY":
            case "STOPPED":
                return "pill-unhealthy";
            case "RECOVERING":
            case "DEGRADED":
            case "PARTIAL":
                return "pill-recovering";
            case "DISABLED":
                return "pill-disabled";
            default:
                return "pill-neutral";
        }
    }

    function statusTextClass(value) {
        switch (value) {
            case "HEALTHY":
            case "COMPLETED":
                return "status-text-healthy";
            case "UNHEALTHY":
            case "FAILED":
            case "REJECTED":
                return "status-text-unhealthy";
            case "RECOVERING":
            case "CONNECTING":
                return "status-text-recovering";
            case "DISABLED":
                return "status-text-disabled";
            case "ACTIVE":
                return "status-text-active";
            default:
                return "";
        }
    }

    function setPill(element, value) {
        if (!element) return;
        element.className = `pill ${pillClass(value)}`;
        element.innerHTML = `<span class="dot"></span><span>${esc(stateLabel(value))}</span>`;
    }

    function toast(message, type = "") {
        const element = $("toast");
        element.textContent = message;
        element.className = `toast show ${type}`.trim();
        clearTimeout(state.toastTimer);
        state.toastTimer = setTimeout(() => {
            element.className = "toast";
        }, 4000);
    }

    async function api(path, options = {}) {
        const response = await fetch(path, {
            headers: { "Accept": "application/json", ...(options.body ? { "Content-Type": "application/json" } : {}) },
            ...options
        });
        if (!response.ok) {
            let message = `HTTP ${response.status}`;
            try {
                const body = await response.json();
                if (body && body.message) message = body.message;
            } catch (ignored) {
                // Keep the status-based message.
            }
            throw new Error(message);
        }
        if (response.status === 204) return null;
        return response.json();
    }

    // ------------------------------------------------------------------
    // Refresh loop
    // ------------------------------------------------------------------

    async function refreshAll() {
        if (state.loading) return;
        state.loading = true;
        try {
            const [overview, metrics, events, algorithm, health] = await Promise.all([
                api("/api/overview"),
                api("/api/metrics"),
                api("/api/events?limit=40"),
                api("/api/algorithm"),
                api("/api/health")
            ]);

            renderOverview(overview);
            renderBackends(metrics.backends);
            renderConnections(metrics.connections);
            renderTraffic(metrics.backends);
            renderLatency(metrics.latency);
            renderHealth(health);
            renderEvents(events);
            renderAlgorithm(algorithm);

            $("live-indicator").classList.remove("stale");
            $("footer-updated").textContent = `Last update ${new Date().toLocaleTimeString([], { hour12: false })}`;
        } catch (error) {
            $("live-indicator").classList.add("stale");
            const now = Date.now();
            if (now - state.lastErrorAt > 10000) {
                state.lastErrorAt = now;
                toast(`Cannot refresh dashboard: ${error.message}`, "error");
            }
        } finally {
            state.loading = false;
        }
    }

    function startPolling() {
        clearInterval(state.pollTimer);
        state.pollTimer = setInterval(refreshAll, POLL_MS);
    }

    // ------------------------------------------------------------------
    // Renderers
    // ------------------------------------------------------------------

    function renderOverview(o) {
        setPill($("system-status"), o.systemStatus);
        $("kpi-port").textContent = o.listeningPort > 0 ? o.listeningPort : "—";
        $("kpi-port-sub").textContent = o.proxyRunning ? `TCP proxy · dashboard :${o.dashboardPort}` : "proxy stopped";
        $("kpi-uptime").textContent = formatUptime(o.uptimeSeconds);
        $("kpi-total").textContent = num(o.totalConnections);
        $("kpi-total-sub").textContent = `${num(o.completedConnections)} completed · ${num(o.clientMessages)} messages`;
        $("kpi-active").textContent = num(o.activeConnections);
        $("kpi-active-sub").textContent = `${num(o.successfulConnections)} established`;
        $("kpi-failed").textContent = num(o.failedConnections);
        $("kpi-failed-sub").textContent = `${num(o.rejectedConnections)} rejected · ${num(o.errorCount)} errors`;
        $("kpi-failover").textContent = num(o.backendFailureCount);
        $("kpi-failover-sub").textContent = `${num(o.failoverCount)} connection failovers`;
    }

    function renderBackends(backends) {
        state.backends = backends;
        const grid = $("backend-grid");
        const healthy = backends.filter(b => b.state === "HEALTHY").length;
        const active = backends.reduce((sum, b) => sum + (b.activeConnections || 0), 0);
        $("backends-summary").textContent =
            `${backends.length} registered · ${healthy} healthy · ${active} active proxied connections`;

        if (!backends.length) {
            grid.innerHTML = `<div class="empty-row">No backends registered. Add one below or edit config/netroute.yml.</div>`;
            return;
        }

        grid.innerHTML = backends.map((b) => {
            const avgLatency = b.responseSamples > 0
                ? b.averageResponseTimeMs
                : (b.lastHealthCheckLatencyMs || 0);
            const latencyLabel = b.responseSamples > 0 ? "Avg RTT" : "Health RTT";
            const lastCheck = b.lastHealthCheckEpochMs > 0
                ? `${formatTime(b.lastHealthCheckEpochMs)} · ${b.lastHealthCheckLatencyMs} ms`
                : "not checked yet";
            const failureTitle = b.lastFailureReason ? ` title="${esc(b.lastFailureReason)}"` : "";
            const availability = formatPercent(b.availabilityPercent);
            return `
            <article class="backend-card state-${esc(b.state.toLowerCase())}">
                <div class="backend-head">
                    <div>
                        <div class="backend-name">${esc(b.name)}</div>
                        <div class="backend-address">${esc(b.host)}:${b.port} · weight ${b.weight}</div>
                    </div>
                    <span class="pill ${pillClass(b.state)}"><span class="dot"></span><span>${esc(stateLabel(b.state))}</span></span>
                </div>
                <div class="backend-metrics">
                    <div class="metric"><span>Active</span><strong>${num(b.activeConnections)}</strong></div>
                    <div class="metric"><span>Total</span><strong>${num(b.totalConnections)}</strong></div>
                    <div class="metric"><span>${latencyLabel}</span><strong>${formatMs(avgLatency)}</strong></div>
                    <div class="metric"${failureTitle}><span>Checks ✓/✗</span><strong>${num(b.healthCheckSuccesses)} / ${num(b.healthCheckFailures)}</strong></div>
                    <div class="metric"><span>Availability</span><strong>${availability}</strong></div>
                    <div class="metric"><span>Uptime</span><strong>${formatUptime(b.uptimeSeconds)}</strong></div>
                </div>
                <div class="backend-foot">
                    <span class="backend-health-line">Last check ${esc(lastCheck)}${b.state === "RECOVERING" ? ` · ${b.consecutiveHealthSuccesses} success streak` : ""}</span>
                    <div class="backend-actions">
                        <button class="btn" type="button" data-action="${b.enabled ? "disable" : "enable"}" data-id="${esc(b.id)}">
                            ${b.enabled ? "Disable" : "Enable"}
                        </button>
                        <button class="btn btn-danger" type="button" data-action="remove" data-id="${esc(b.id)}">Remove</button>
                    </div>
                </div>
            </article>`;
        }).join("");
    }

    function renderConnections(connections) {
        $("connections-active").textContent = num(connections.activeCount);
        $("connections-completed").textContent = num(connections.completedConnections);
        $("connections-avg").textContent = formatDuration(connections.averageDurationMs);

        const rows = [];
        for (const connection of connections.active || []) {
            rows.push(connectionRow(connection, true));
        }
        for (const connection of (connections.recent || []).slice(0, 20)) {
            rows.push(connectionRow(connection, false));
        }
        $("connections-body").innerHTML = rows.length
            ? rows.join("")
            : `<tr><td colspan="8" class="empty-row">Waiting for traffic…</td></tr>`;
    }

    function connectionRow(c, active) {
        const messages = `${num(c.clientMessages)} / ${num(c.backendMessages)}`;
        const bytes = formatBytes((c.bytesToBackend || 0) + (c.bytesToClient || 0));
        const backend = c.backendName ? `${c.backendName}` : "—";
        const detail = c.detail ? ` title="${esc(c.detail)}"` : "";
        return `<tr${detail}>
            <td class="mono">#${c.id}</td>
            <td class="mono">${esc(c.clientAddress)}</td>
            <td>${esc(backend)}</td>
            <td class="${statusTextClass(c.status)}">${esc(c.status)}${active ? "" : ""}</td>
            <td>${formatDuration(c.durationMs)}</td>
            <td class="mono">${messages}</td>
            <td>${bytes}</td>
            <td class="mono">${formatTime(c.startedAtEpochMs)}</td>
        </tr>`;
    }

    function renderHealth(health) {
        setPill($("health-status"), health.status);
        $("health-subtitle").textContent =
            `${health.healthy} healthy · ${health.recovering} recovering · ${health.unhealthy} unhealthy · ${health.disabled} disabled`;

        $("health-body").innerHTML = health.backends.length
            ? health.backends.map((b) => `
                <tr>
                    <td><strong>${esc(b.name)}</strong></td>
                    <td class="${statusTextClass(b.state)}">${esc(stateLabel(b.state))}</td>
                    <td class="mono">${formatTime(b.lastHealthCheckEpochMs)}</td>
                    <td>${b.lastHealthCheckEpochMs > 0 ? b.lastHealthCheckLatencyMs + " ms" : "—"}</td>
                    <td class="mono">${num(b.healthCheckSuccesses)} / ${num(b.healthCheckFailures)}</td>
                    <td>${formatPercent(b.availabilityPercent)}</td>
                </tr>`).join("")
            : `<tr><td colspan="6" class="empty-row">No backends registered</td></tr>`;
    }

    function renderEvents(events) {
        $("events-count").textContent = `${events.length} events`;
        $("events-list").innerHTML = events.length
            ? events.slice(0, 30).map((event) => `
                <li class="event-item">
                    <span class="event-time">${formatTime(event.timestampEpochMs)}</span>
                    <span class="event-severity ${esc((event.severity || "info").toLowerCase())}"></span>
                    <span class="event-body">
                        <span class="event-type">${esc(event.type)}</span>
                        ${event.backendId ? `<span class="event-backend"> · ${esc(event.backendId)}</span>` : ""}
                        ${event.connectionId ? `<span class="event-backend"> · #${event.connectionId}</span>` : ""}
                        <span class="event-message">${esc(event.message)}</span>
                    </span>
                </li>`).join("")
            : `<li class="event-item empty">Waiting for events…</li>`;
    }

    function renderAlgorithm(algorithm) {
        state.lastAlgorithm = algorithm;
        const select = $("algorithm-select");
        if (document.activeElement !== select) {
            select.value = algorithm.algorithm;
        }
        $("algorithm-active").textContent = algorithm.displayName;
        $("weight-connection").textContent = algorithm.connectionWeight.toFixed(2);
        $("weight-latency").textContent = algorithm.latencyWeight.toFixed(2);
        $("weight-baseline").textContent = `${algorithm.latencyBaselineMs.toFixed(1)} ms`;
        $("weight-penalty").textContent = algorithm.healthPenalty.toFixed(1);
    }

    function renderTraffic(backends) {
        const total = backends.reduce((sum, b) => sum + (b.totalConnections || 0), 0);
        $("traffic-empty").classList.toggle("hidden", total > 0);
        $("traffic-chart").classList.toggle("hidden", total === 0);

        $("traffic-legend").innerHTML = backends.map((b, index) => `
            <span><i style="background:${COLORS[index % COLORS.length]}"></i>${esc(b.name)}: ${num(b.totalConnections)}</span>
        `).join("");

        if (typeof Chart === "undefined") return;
        const labels = backends.map(b => b.name);
        const values = backends.map(b => b.totalConnections || 0);
        const colors = backends.map((_, index) => COLORS[index % COLORS.length]);

        if (!state.trafficChart) {
            state.trafficChart = new Chart($("traffic-chart"), {
                type: "doughnut",
                data: {
                    labels,
                    datasets: [{
                        data: values,
                        backgroundColor: colors,
                        borderColor: "#0f1726",
                        borderWidth: 3,
                        hoverOffset: 5
                    }]
                },
                options: {
                    responsive: true,
                    maintainAspectRatio: false,
                    cutout: "64%",
                    plugins: {
                        legend: { display: false },
                        tooltip: {
                            callbacks: {
                                label: (context) => ` ${context.label}: ${context.parsed} connections`
                            }
                        }
                    }
                }
            });
        } else {
            state.trafficChart.data.labels = labels;
            state.trafficChart.data.datasets[0].data = values;
            state.trafficChart.data.datasets[0].backgroundColor = colors;
            state.trafficChart.update("none");
        }
    }

    function renderLatency(latency) {
        if (typeof Chart === "undefined") return;
        const series = latency.backends || [];
        const maxLength = Math.max(1, ...series.map(s => (s.samples || []).length));
        const base = series.find(s => (s.samples || []).length === maxLength);
        const labels = [];
        if (base && base.samples.length) {
            for (const sample of base.samples) {
                labels.push(formatTime(sample.timestampEpochMs));
            }
        } else {
            for (let i = 0; i < maxLength; i++) labels.push(String(i + 1));
        }

        const datasets = series.map((s, index) => {
            const samples = (s.samples || []).slice(-maxLength);
            const padding = maxLength - samples.length;
            const data = new Array(padding).fill(null)
                .concat(samples.map(sample => sample.success ? sample.latencyMs : sample.latencyMs));
            return {
                label: s.name,
                data,
                borderColor: COLORS[index % COLORS.length],
                backgroundColor: COLORS[index % COLORS.length] + "22",
                borderWidth: 2,
                pointRadius: 0,
                pointHoverRadius: 3,
                tension: 0.25,
                spanGaps: true
            };
        });

        if (!state.latencyChart) {
            state.latencyChart = new Chart($("latency-chart"), {
                type: "line",
                data: { labels, datasets },
                options: {
                    responsive: true,
                    maintainAspectRatio: false,
                    interaction: { mode: "index", intersect: false },
                    scales: {
                        x: {
                            grid: { color: "rgba(30, 44, 66, 0.55)" },
                            ticks: { color: "#8da2ba", maxTicksLimit: 7, font: { size: 10 } }
                        },
                        y: {
                            beginAtZero: true,
                            grid: { color: "rgba(30, 44, 66, 0.55)" },
                            ticks: { color: "#8da2ba", font: { size: 10 }, callback: (v) => `${v} ms` }
                        }
                    },
                    plugins: {
                        legend: {
                            labels: { color: "#8da2ba", boxWidth: 10, boxHeight: 10, usePointStyle: true, font: { size: 11 } }
                        }
                    }
                }
            });
        } else {
            state.latencyChart.data.labels = labels;
            state.latencyChart.data.datasets = datasets;
            state.latencyChart.update("none");
        }
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    async function changeAlgorithm(value) {
        const select = $("algorithm-select");
        select.disabled = true;
        try {
            const result = await api("/api/algorithm", {
                method: "PUT",
                body: JSON.stringify({ algorithm: value })
            });
            renderAlgorithm(result);
            toast(`Algorithm switched to ${result.displayName}`, "success");
            refreshAll();
        } catch (error) {
            if (state.lastAlgorithm) select.value = state.lastAlgorithm.algorithm;
            toast(`Could not change algorithm: ${error.message}`, "error");
        } finally {
            select.disabled = false;
        }
    }

    async function toggleBackend(id, enable) {
        try {
            await api(`/api/backends/${encodeURIComponent(id)}/${enable ? "enable" : "disable"}`, { method: "PUT" });
            toast(`${id} ${enable ? "enabled" : "disabled"}`, "success");
            refreshAll();
        } catch (error) {
            toast(`Backend update failed: ${error.message}`, "error");
        }
    }

    async function removeBackend(id, name) {
        if (!window.confirm(`Remove ${name} (${id}) from NetRoute?\nExisting connections will finish, but no new traffic will be routed to it.`)) {
            return;
        }
        try {
            await api(`/api/backends/${encodeURIComponent(id)}`, { method: "DELETE" });
            toast(`${name} removed`, "success");
            refreshAll();
        } catch (error) {
            toast(`Could not remove backend: ${error.message}`, "error");
        }
    }

    async function addBackend(event) {
        event.preventDefault();
        const form = event.target;
        const data = new FormData(form);
        const payload = {
            id: (data.get("id") || "").trim(),
            name: (data.get("name") || "").trim(),
            host: (data.get("host") || "").trim(),
            port: Number(data.get("port")),
            weight: Number(data.get("weight")),
            enabled: true
        };
        const submit = form.querySelector("button[type=submit]");
        submit.disabled = true;
        try {
            await api("/api/backends", { method: "POST", body: JSON.stringify(payload) });
            toast(`${payload.name} registered; waiting for health checks`, "success");
            form.reset();
            refreshAll();
        } catch (error) {
            toast(`Could not add backend: ${error.message}`, "error");
        } finally {
            submit.disabled = false;
        }
    }

    // ------------------------------------------------------------------
    // Wiring
    // ------------------------------------------------------------------

    function init() {
        if (typeof Chart !== "undefined") {
            Chart.defaults.color = "#8da2ba";
            Chart.defaults.font.family = '"Segoe UI", system-ui, -apple-system, Arial, sans-serif';
        }

        $("algorithm-select").addEventListener("change", (event) => changeAlgorithm(event.target.value));
        $("add-backend-form").addEventListener("submit", addBackend);
        $("refresh-button").addEventListener("click", refreshAll);

        $("backend-grid").addEventListener("click", (event) => {
            const button = event.target.closest("button[data-action]");
            if (!button) return;
            const id = button.dataset.id;
            const action = button.dataset.action;
            if (action === "enable") toggleBackend(id, true);
            else if (action === "disable") toggleBackend(id, false);
            else if (action === "remove") {
                const backend = state.backends.find(b => b.id === id);
                removeBackend(id, backend ? backend.name : id);
            }
        });

        document.addEventListener("visibilitychange", () => {
            if (document.hidden) {
                clearInterval(state.pollTimer);
            } else {
                refreshAll();
                startPolling();
            }
        });

        refreshAll();
        startPolling();
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", init);
    } else {
        init();
    }
})();

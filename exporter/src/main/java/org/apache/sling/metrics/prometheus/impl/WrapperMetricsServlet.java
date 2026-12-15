/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.impl;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.servlet.Servlet;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.FieldOption;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.http.whiteboard.propertytypes.HttpWhiteboardContextSelect;
import org.osgi.service.http.whiteboard.propertytypes.HttpWhiteboardServletPattern;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.Metric;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.MetricRegistryListener;
import com.codahale.metrics.Timer;

import io.prometheus.client.Collector;
import io.prometheus.client.Collector.MetricFamilySamples;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.dropwizard.DropwizardExports;
import io.prometheus.client.exporter.MetricsServlet;

/**
 * Exports metrics taking into account multiple registry instances
 * 
 * <p>For historical reasons, Sling and Oak have their own metrics registry implementations. This
 * may occur for other applications as well so we take care to gracefully handle multiple child
 * registries.</p>
 */
@HttpWhiteboardServletPattern("/metrics")
@HttpWhiteboardContextSelect("(osgi.http.whiteboard.context.name=org.osgi.service.http)")
@Component(service = Servlet.class)
@Designate(ocd = WrapperMetricsServletConfiguration.class)
public class WrapperMetricsServlet extends MetricsServlet {

    private static final long serialVersionUID = 1L;
    private static final String SERVICE_ID = "service.id";
    private static final Pattern LOG_CONTROL_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    
    private final MetricRegistry metrics = new MetricRegistry();
    private final ReentrantLock nativeRegistryLock = new ReentrantLock();
    // Under nativeRegistryLock; the first candidate owns the aggregate entry until it is removed.
    private final Map<String, Map<CopyMetricRegistryListener, Metric>> nativeCandidates = new HashMap<>();
    @SuppressWarnings("squid:S2226")
    private Collector exports;
    private final Logger log = LoggerFactory.getLogger(getClass());
    private final AtomicLong lastNativeCollision = new AtomicLong();
    private final Map<Collector, ExtensionWarnings> extensionWarnings =
            Collections.synchronizedMap(new WeakHashMap<>());
    
    private final ConcurrentMap<MetricRegistry, CopyMetricRegistryListener> childRegistries = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, String> nativePrefixes = new ConcurrentHashMap<>();

    @Reference(
            target = "(sling.metrics.prometheus.extension=true)",
            cardinality = ReferenceCardinality.MULTIPLE,
            fieldOption = FieldOption.UPDATE,
            policy = ReferencePolicy.DYNAMIC)
    private final List<Collector> additionalCollectors = new CopyOnWriteArrayList<>();

    private final AtomicReference<BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>>>
            viewCollector = new AtomicReference<>();

    @Activate
    public WrapperMetricsServlet() {
        DropwizardExports nativeExports = new DropwizardExports(metrics);
        this.exports = new Collector() {
            @Override
            public List<MetricFamilySamples> collect() {
                return collectFamilies(nativeExports, List.copyOf(additionalCollectors));
            }
        };
        CollectorRegistry.defaultRegistry.register(this.exports);
    }

    /** Collects all requested families before opening the response writer. */
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        String[] names = request.getParameterValues("name[]");
        Set<String> filter = names == null ? Collections.emptySet() : new HashSet<>(Arrays.asList(names));
        List<MetricFamilySamples> families;
        try {
            families = Collections.list(CollectorRegistry.defaultRegistry.filteredMetricFamilySamples(filter));
        } catch (RuntimeException | LinkageError e) {
            log.warn("Unable to collect Prometheus metrics", e);
            sendScrapeError(response);
            return;
        }
        try {
            new ScrapeResponse(families).write(request, response);
        } catch (IOException e) {
            log.debug("Unable to write the Prometheus metrics response", e);
            sendScrapeError(response);
        } catch (RuntimeException | LinkageError | ServletException e) {
            log.warn("Unable to render Prometheus metrics", e);
            sendScrapeError(response);
        }
    }

    private void sendScrapeError(HttpServletResponse response) {
        if (!response.isCommitted()) {
            try {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            } catch (IOException e) {
                log.debug("Unable to write the Prometheus error response", e);
            }
        }
    }

    @Reference(service = BiConsumer.class, target = "(sling.metrics.prometheus.view=true)",
            cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC)
    void bindViewCollector(BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> collector) {
        viewCollector.set(collector);
    }

    void unbindViewCollector(BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> collector) {
        viewCollector.compareAndSet(collector, null);
    }

    private static final class ScrapeResponse extends MetricsServlet {
        private static final long serialVersionUID = 1L;

        private ScrapeResponse(List<MetricFamilySamples> families) {
            // Delegate format negotiation without collecting again after opening the response.
            super(new CollectorRegistry(false) {
                @Override
                public Enumeration<MetricFamilySamples> filteredMetricFamilySamples(Set<String> names) {
                    return Collections.enumeration(families);
                }
            });
        }

        private void write(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException {
            super.doGet(request, response);
        }
    }

    List<MetricFamilySamples> collectFamilies(Collector nativeExports, List<Collector> extensions) {
        var shared = viewCollector.get();
        if (shared != null) {
            return collectView(extensions, shared);
        }
        List<MetricFamilySamples> nativeFamilies = nativeExports.collect();
        if (extensions.isEmpty()) {
            return nativeFamilies;
        }
        Map<SeriesKey, Set<String>> nativeOwners = indexOwners(nativeFamilies);
        Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        Set<SeriesKey> extensionSeries = new HashSet<>();
        collectExtensions(extensions, family -> addFamily(family, families, extensionSeries,
                sample -> ownedByOtherFamily(nativeOwners, family, sample)));
        nativeFamilies.forEach(family -> families.putIfAbsent(family.name, family));
        return new ArrayList<>(families.values());
    }

    List<MetricFamilySamples> collectView(List<Collector> extensions,
            BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> shared) {
        SharedScrape scrape = new SharedScrape();
        // A failure of the view itself must fail the scrape, not return a partial success.
        shared.accept(Map.copyOf(nativePrefixes), scrape::offer);
        if (!extensions.isEmpty()) {
            Map<SeriesKey, Set<String>> nativeOwners = indexOwners(scrape.nativeFamilies.values());
            collectExtensions(extensions, family -> scrape.addProjection(family,
                    sample -> ownedByOtherFamily(nativeOwners, family, sample)));
        }
        scrape.nativeFamilies.values().forEach(family ->
                addFamily(family, scrape.families, scrape.emitted, sample -> false));
        return new ArrayList<>(scrape.families.values());
    }

    private static Map<SeriesKey, Set<String>> indexOwners(Iterable<MetricFamilySamples> families) {
        Map<SeriesKey, Set<String>> owners = new HashMap<>();
        for (MetricFamilySamples family : families) {
            for (Sample sample : family.samples) {
                owners.computeIfAbsent(new SeriesKey(sample), key -> new HashSet<>()).add(family.name);
            }
        }
        return owners;
    }

    private static boolean ownedByOtherFamily(
            Map<SeriesKey, Set<String>> ownersBySeries, MetricFamilySamples family, Sample sample) {
        Set<String> owners = ownersBySeries.get(new SeriesKey(sample));
        return owners != null && (owners.size() != 1 || !owners.contains(family.name));
    }

    private void collectExtensions(List<Collector> extensions, Predicate<MetricFamilySamples> accept) {
        for (Collector collector : extensions) {
            List<MetricFamilySamples> extensionFamilies;
            try {
                extensionFamilies = collector.collect();
            } catch (RuntimeException | LinkageError e) {
                ExtensionWarnings warnings = extensionWarnings.computeIfAbsent(collector, key -> new ExtensionWarnings());
                if (shouldWarn(warnings.lastFailure)) {
                    log.warn("Unable to collect Prometheus extension {}", collector.getClass().getName(), e);
                } else {
                    log.debug("Unable to collect Prometheus extension {}", collector.getClass().getName(), e);
                }
                continue;
            }
            for (MetricFamilySamples family : extensionFamilies) {
                if (!accept.test(family)) {
                    logExtensionCollision(collector, family.name);
                }
            }
        }
    }

    private void logExtensionCollision(Collector collector, String familyName) {
        ExtensionWarnings warnings = extensionWarnings.computeIfAbsent(collector, key -> new ExtensionWarnings());
        String name = safeLogName(familyName);
        if (shouldWarn(warnings.lastCollision)) {
            log.warn("Dropped colliding Prometheus family {} from extension {}", name, collector.getClass().getName());
        } else {
            log.debug("Dropped colliding Prometheus family {} from extension {}", name, collector.getClass().getName());
        }
    }

    private static boolean shouldWarn(AtomicLong lastWarning) {
        long now = System.nanoTime();
        long previous = lastWarning.get();
        return (previous == 0 || now - previous >= TimeUnit.MINUTES.toNanos(1))
                && lastWarning.compareAndSet(previous, now);
    }

    private static String safeLogName(String name) {
        return LOG_CONTROL_CHARACTERS.matcher(name).replaceAll("");
    }

    private static final class ExtensionWarnings {
        private final AtomicLong lastFailure = new AtomicLong();
        private final AtomicLong lastCollision = new AtomicLong();
    }

    private static boolean addFamily(MetricFamilySamples family, Map<String, MetricFamilySamples> families,
            Set<SeriesKey> emitted, Predicate<Sample> ownedByOtherFamily) {
        if (families.containsKey(family.name)) {
            return false;
        }
        Set<SeriesKey> keys = new HashSet<>();
        for (Sample sample : family.samples) {
            SeriesKey key = new SeriesKey(sample);
            if (emitted.contains(key) || !keys.add(key) || ownedByOtherFamily.test(sample)) {
                return false;
            }
        }
        emitted.addAll(keys);
        families.put(family.name, family);
        return true;
    }

    private final class SharedScrape {
        private final Map<String, NativeClaim> nativeClaims = new HashMap<>();
        private final Map<String, Optional<MetricFamilySamples>> nativeReadings = new HashMap<>();
        private final Map<String, MetricFamilySamples> nativeFamilies = new LinkedHashMap<>();
        private final Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        private final Set<SeriesKey> emitted = new HashSet<>();

        private SharedScrape() {
            metrics.getMetrics().forEach((name, metric) -> {
                String family = Collector.sanitizeMetricName(metric instanceof Meter ? name + "_total" : name);
                NativeClaim claim = new NativeClaim(name, family, metric);
                if (metric instanceof Timer || metric instanceof Histogram) {
                    nativeClaims.putIfAbsent(family + "_count", claim);
                } else {
                    nativeClaims.put(family, claim);
                }
            });
        }

        private boolean offer(String nativeName, Supplier<MetricFamilySamples> render) {
            if (nativeName == null) {
                MetricFamilySamples family = render.get();
                return family != null && addProjection(family, sample -> false);
            }
            return nativeReadings.computeIfAbsent(nativeName, name -> Optional.ofNullable(render.get()))
                    .map(this::rememberNative).orElse(false);
        }

        private boolean rememberNative(MetricFamilySamples family) {
            nativeFamilies.putIfAbsent(family.name, family);
            return true;
        }

        private boolean addProjection(MetricFamilySamples family, Predicate<Sample> reserved) {
            return addFamily(family, families, emitted, sample -> {
                if (reserved.test(sample)) {
                    return true;
                }
                NativeClaim claim = nativeClaims.get(sample.name);
                if (!sample.labelNames.isEmpty() || claim == null || claim.matchesFamily(family)
                        || families.containsKey(claim.family)) {
                    return false;
                }
                // Render a contested native metric only once, even if it is removed during this scrape.
                return nativeReadings.computeIfAbsent(claim.name, name -> capture(claim))
                        .map(this::rememberNative).orElse(false);
            });
        }

        private Optional<MetricFamilySamples> capture(NativeClaim claim) {
            MetricRegistry snapshot = new MetricRegistry();
            snapshot.register(claim.name, claim.metric);
            try {
                return new DropwizardExports(snapshot).collect().stream().findFirst();
            } catch (RuntimeException | LinkageError e) {
                log.warn("Unable to render conflicting native metric {}", safeLogName(claim.name), e);
                return Optional.empty();
            }
        }
    }

    private static final class NativeClaim {
        private final String name;
        private final String family;
        private final Metric metric;

        private NativeClaim(String name, String family, Metric metric) {
            this.name = name;
            this.family = family;
            this.metric = metric;
        }

        private boolean matchesFamily(MetricFamilySamples candidate) {
            return family.equals(candidate.name) || metric instanceof Meter && candidate.type == Collector.Type.COUNTER
                    && family.equals(candidate.name + "_total");
        }
    }

    @Deactivate
    public void deactivate() {
        CollectorRegistry.defaultRegistry.unregister(this.exports);
    }

    @Reference(service = MetricRegistry.class, cardinality = ReferenceCardinality.MULTIPLE,
            policy = ReferencePolicy.DYNAMIC, policyOption = ReferencePolicyOption.GREEDY)
    void bindMetricRegistry(MetricRegistry metricRegistry, Map<String, Object> properties) {
        
        log.info("Binding Metrics Registry...");
        
        String name = registryName(metricRegistry, properties);
        
        CopyMetricRegistryListener listener = new CopyMetricRegistryListener(metricRegistry, name);
        Object serviceId = properties.get(SERVICE_ID);
        if (serviceId instanceof Long) {
            nativePrefixes.put((Long) serviceId, name);
        }
        try {
            listener.start();
            childRegistries.put(metricRegistry, listener);
        } catch (RuntimeException | LinkageError failure) {
            if (serviceId instanceof Long) {
                nativePrefixes.remove(serviceId, name);
            }
            throw failure;
        }
        log.info("Bound Metrics Registry {} ", safeLogName(name));
    }

    void unbindMetricRegistry(MetricRegistry metricRegistry, Map<String, Object> properties) {
        String name = registryName(metricRegistry, properties);
        Object serviceId = properties.get(SERVICE_ID);
        CopyMetricRegistryListener metricRegistryListener = childRegistries.remove(metricRegistry);
        if (metricRegistryListener != null)
            metricRegistryListener.stop();
        if (serviceId instanceof Long) {
            nativePrefixes.remove(serviceId);
        }
        log.info("Unbound Metrics Registry {} ", safeLogName(name));
    }

    private String registryName(MetricRegistry metricRegistry, Map<String, Object> properties) {
        String name = (String) properties.get("name");
        if (name == null)
            name = metricRegistry.toString();
        return name;
    }

    private static final class SeriesKey {
        private final String name;
        private final Map<String, String> labels;

        private SeriesKey(Sample sample) {
            name = sample.name;
            labels = new HashMap<>();
            for (int i = 0; i < sample.labelNames.size(); i++) {
                labels.put(sample.labelNames.get(i), sample.labelValues.get(i));
            }
        }


        @Override
        public boolean equals(Object other) {
            if (!(other instanceof SeriesKey)) {
                return false;
            }
            SeriesKey key = (SeriesKey) other;
            return name.equals(key.name) && labels.equals(key.labels);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, labels);
        }
    }
    
    private final class CopyMetricRegistryListener implements MetricRegistryListener {

        private final MetricRegistry child;
        private final String name;
        private final Set<String> contributed = new HashSet<>();
        private boolean stopped;

        private CopyMetricRegistryListener(MetricRegistry child, String name) {
            this.child = child;
            this.name = name;
        }
        
        public void start() {
            try {
                child.addListener(this);
            } catch (RuntimeException | LinkageError failure) {
                stop();
                throw failure;
            }
        }
        
        public void stop() {
            child.removeListener(this);
            nativeRegistryLock.lock();
            try {
                stopped = true;
                contributed.forEach(this::removeCandidate);
                contributed.clear();
            } finally {
                nativeRegistryLock.unlock();
            }
        }

        @Override
        public void onGaugeAdded(String name, Gauge<?> gauge) {
            reconcileMetric(name);
            
        }

        @Override
        public void onGaugeRemoved(String name) {
            reconcileMetric(name);
            
        }

        @Override
        public void onCounterAdded(String name, Counter counter) {
            reconcileMetric(name);
        }

        @Override
        public void onCounterRemoved(String name) {
            reconcileMetric(name);
        }

        @Override
        public void onHistogramAdded(String name, Histogram histogram) {
            reconcileMetric(name);
        }

        @Override
        public void onHistogramRemoved(String name) {
            reconcileMetric(name);
        }

        @Override
        public void onMeterAdded(String name, Meter meter) {
            reconcileMetric(name);
        }

        @Override
        public void onMeterRemoved(String name) {
            reconcileMetric(name);
        }

        @Override
        public void onTimerAdded(String name, Timer timer) {
            reconcileMetric(name);
        }

        @Override
        public void onTimerRemoved(String name) {
            reconcileMetric(name);
        }

        private void reconcileMetric(String metricName) {
            String qualifiedName = getMetricName(metricName);
            boolean duplicate;
            nativeRegistryLock.lock();
            try {
                if (stopped) {
                    return;
                }
                // Child map updates precede notifications, which may arrive out of order.
                Metric current = child.getMetrics().get(metricName);
                if (!(current instanceof Gauge<?> || current instanceof Counter || current instanceof Histogram
                        || current instanceof Meter || current instanceof Timer)) {
                    if (contributed.remove(qualifiedName)) {
                        removeCandidate(qualifiedName);
                    }
                    return;
                }
                Map<CopyMetricRegistryListener, Metric> candidates =
                        nativeCandidates.computeIfAbsent(qualifiedName, key -> new LinkedHashMap<>());
                Metric previous = candidates.get(this);
                if (previous == current) {
                    return;
                }
                if (candidates.isEmpty()) {
                    metrics.register(qualifiedName, current);
                } else if (candidates.keySet().iterator().next() == this) {
                    metrics.remove(qualifiedName);
                    metrics.register(qualifiedName, current);
                }
                duplicate = previous == null && !candidates.isEmpty();
                candidates.put(this, current);
                contributed.add(qualifiedName);
            } finally {
                nativeRegistryLock.unlock();
            }
            if (duplicate) {
                String safeName = safeLogName(qualifiedName);
                if (shouldWarn(lastNativeCollision)) {
                    log.warn("Metric {} already has a native registry owner (repeat collisions logged at debug)", safeName);
                } else {
                    log.debug("Metric {} already has a native registry owner", safeName);
                }
            }
        }

        private void removeCandidate(String qualifiedName) {
            Map<CopyMetricRegistryListener, Metric> candidates = nativeCandidates.get(qualifiedName);
            boolean winning = candidates.keySet().iterator().next() == this;
            candidates.remove(this);
            if (winning) {
                metrics.remove(qualifiedName);
            }
            if (candidates.isEmpty()) {
                nativeCandidates.remove(qualifiedName);
            } else if (winning) {
                metrics.register(qualifiedName, candidates.values().iterator().next());
            }
        }

        private String getMetricName(String metricName) {
            return name + "_" + metricName;
        }
    }
}

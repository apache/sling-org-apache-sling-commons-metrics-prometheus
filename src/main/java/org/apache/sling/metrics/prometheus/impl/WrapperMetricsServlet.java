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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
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
    private final Collector exports;
    private final Logger log = LoggerFactory.getLogger(getClass());
    private final AtomicLong lastNativeCollision = new AtomicLong();
    
    private final ConcurrentMap<MetricRegistry, CopyMetricRegistryListener> childRegistries = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, String> nativePrefixes = new ConcurrentHashMap<>();

    private final AtomicReference<BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>>>
            viewCollector = new AtomicReference<>();

    @Activate
    public WrapperMetricsServlet() {
        DropwizardExports nativeExports = new DropwizardExports(metrics);
        this.exports = new Collector() {
            @Override
            public List<MetricFamilySamples> collect() {
                var shared = viewCollector.get();
                return shared == null ? nativeExports.collect() : collectView(shared);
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

    @Reference(service = BiConsumer.class, target = "(sling.metrics.prometheus.view=true)",
            cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC)
    void bindViewCollector(BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> collector) {
        viewCollector.set(collector);
    }

    void unbindViewCollector(BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> collector) {
        viewCollector.compareAndSet(collector, null);
    }

    List<MetricFamilySamples> collectView(
            BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> shared) {
        SharedScrape scrape = new SharedScrape();
        // A failure of the view itself must fail the scrape, not return a partial success.
        shared.accept(Map.copyOf(nativePrefixes), scrape::offer);
        scrape.nativeFamilies.values().forEach(family ->
                addFamily(family, scrape.families, scrape.emitted, sample -> false));
        return new ArrayList<>(scrape.families.values());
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

    private static boolean shouldWarn(AtomicLong lastWarning) {
        long now = System.nanoTime();
        long previous = lastWarning.get();
        return (previous == 0 || now - previous >= TimeUnit.MINUTES.toNanos(1))
                && lastWarning.compareAndSet(previous, now);
    }

    private static String safeLogName(String name) {
        return LOG_CONTROL_CHARACTERS.matcher(name).replaceAll("");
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
        if (log.isInfoEnabled()) {
            log.info("Bound Metrics Registry {} ", safeLogName(name));
        }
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
        if (log.isInfoEnabled()) {
            log.info("Unbound Metrics Registry {} ", safeLogName(name));
        }
    }

    private String registryName(MetricRegistry metricRegistry, Map<String, Object> properties) {
        String name = (String) properties.get("name");
        if (name == null)
            name = metricRegistry.toString();
        return name;
    }

    /**
     * Writes pre-collected metric families using the Prometheus servlet's response handling.
     *
     * <p>The adapter registry returns the supplied, already-filtered families without
     * querying collectors again. This lets the enclosing servlet finish collection
     * before opening the response writer, so collection failures can produce an error
     * instead of a partially written metrics response. Content negotiation and
     * serialization remain delegated to {@link MetricsServlet}.</p>
     */
    private static final class ScrapeResponse extends MetricsServlet {
        private static final long serialVersionUID = 1L;

        /**
         * Binds response rendering to the families collected for a single request.
         *
         * @param families already-filtered families, retained without copying; must not
         *                 be modified while the response is being written
         */
        private ScrapeResponse(List<MetricFamilySamples> families) {
            super(new CollectorRegistry(false) {
                @Override
                public Enumeration<MetricFamilySamples> filteredMetricFamilySamples(Set<String> names) {
                    return Collections.enumeration(families);
                }
            });
        }

        /**
         * Delegates response formatting and writing without collecting metrics again.
         *
         * @param request original scrape request used for content negotiation
         * @param response destination for the formatted metric families
         * @throws ServletException if the delegated servlet cannot process the request
         * @throws IOException if the response cannot be written
         */
        private void write(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException {
            super.doGet(request, response);
        }
    }

    /**
     * Resolves projected and native metric families for one shared-view scrape.
     *
     * <p>Projected families are accepted first; renderable native families are retained
     * for the final merge in {@link WrapperMetricsServlet#collectView(BiConsumer)}.
     * A projection cannot take an unlabelled sample owned by a different, renderable
     * native family. Family and series collisions reject the whole candidate family
     * rather than publishing only some of its samples.</p>
     *
     * <p>Native metric references are captured at construction, but their values are
     * read lazily. Readings, including empty results, are cached by native metric name
     * so collision checks do not repeatedly evaluate a gauge or lose its identity if
     * it is removed during collection. Instances are confined to one collection.</p>
     */
    private final class SharedScrape {
        private final Map<String, NativeClaim> nativeClaims = new HashMap<>();
        private final Map<String, Optional<MetricFamilySamples>> nativeReadings = new HashMap<>();
        private final Map<String, MetricFamilySamples> nativeFamilies = new LinkedHashMap<>();
        private final Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        private final Set<SeriesKey> emitted = new HashSet<>();

        /**
         * Indexes native sample ownership using Prometheus name sanitization and the
         * meter {@code _total} and timer/histogram {@code _count} suffixes.
         */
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

        /**
         * Renders a projected candidate immediately or retains a cached native reading.
         *
         * @param nativeName registry-qualified native metric name, or {@code null} for a projection
         * @param render lazy renderer whose {@code null} result means no family can be produced
         * @return whether the projection was accepted or a renderable native reading was
         *         retained; retained native families still undergo final collision checks
         */
        private boolean offer(String nativeName, Supplier<MetricFamilySamples> render) {
            if (nativeName == null) {
                MetricFamilySamples family = render.get();
                return family != null && addProjection(family);
            }
            return nativeReadings.computeIfAbsent(nativeName, name -> Optional.ofNullable(render.get()))
                    .map(this::rememberNative).orElse(false);
        }

        /**
         * Keeps the first native reading for a family without reserving its series yet.
         *
         * @return {@code true} to indicate that a renderable native reading is available
         */
        private boolean rememberNative(MetricFamilySamples family) {
            nativeFamilies.putIfAbsent(family.name, family);
            return true;
        }

        /**
         * Accepts a projection only if all its samples pass the collision checks.
         * Contested unlabelled samples trigger a cached native read: a renderable native
         * family keeps ownership, while an empty reading allows the projection through.
         *
         * @return whether the entire family was added to this scrape
         */
        private boolean addProjection(MetricFamilySamples family) {
            return addFamily(family, families, emitted, sample -> {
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

        /**
         * Renders the captured native metric in isolation, even if it has since been
         * removed from the aggregate registry. Rendering failures are logged and leave
         * the contested sample available to a projection.
         *
         * @return the native family, or empty if rendering fails or produces no family
         */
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

    /**
     * Identifies the native metric that may own a contested Prometheus sample.
     *
     * <p>The original registry name supports isolated rendering, while the sanitized
     * family name supports collision checks. The metric reference preserves the
     * captured instance, not its value, if the registry entry is removed or replaced.
     * {@link SharedScrape} confirms ownership by checking whether it can be rendered.</p>
     */
    private static final class NativeClaim {
        private final String name;
        private final String family;
        private final Metric metric;

        /**
         * Captures a native metric's identity without evaluating it.
         *
         * @param name registry-qualified name before Prometheus sanitization
         * @param family sanitized family name, including {@code _total} for meters
         * @param metric native instance to retain for lazy rendering
         */
        private NativeClaim(String name, String family, Metric metric) {
            this.name = name;
            this.family = family;
            this.metric = metric;
        }

        /**
         * Recognizes the claimed family so a same-family projection is not treated as
         * a competing owner. Counter families may omit the {@code _total} suffix that
         * is present in a native meter's sample name.
         *
         * @return whether the candidate matches the claimed family name or its counter equivalent
         */
        private boolean matchesFamily(MetricFamilySamples candidate) {
            return family.equals(candidate.name) || metric instanceof Meter && candidate.type == Collector.Type.COUNTER
                    && family.equals(candidate.name + "_total");
        }
    }

    /**
     * Identifies a Prometheus time series when checking for duplicate samples.
     *
     * <p>Identity consists of the exported sample name and its label name/value pairs,
     * independent of label order. Sample values and timestamps are deliberately
     * excluded: different readings of the same series still collide within a scrape.
     * Label pairs are copied so later changes to the sample's lists cannot change a
     * key already stored in the emitted-series set.</p>
     */
    private static final class SeriesKey {
        private final String name;
        private final Map<String, String> labels;

        /**
         * Captures series identity without retaining the sample's mutable label lists.
         *
         * @param sample exported sample with one value for each label name
         */
        private SeriesKey(Sample sample) {
            name = sample.name;
            labels = new HashMap<>();
            for (int i = 0; i < sample.labelNames.size(); i++) {
                labels.put(sample.labelNames.get(i), sample.labelValues.get(i));
            }
        }


        /**
         * Compares sample names and label pairs without considering label order.
         *
         * @return {@code true} only for another key identifying the same series
         */
        @Override
        public boolean equals(Object other) {
            if (!(other instanceof SeriesKey)) {
                return false;
            }
            SeriesKey key = (SeriesKey) other;
            return name.equals(key.name) && labels.equals(key.labels);
        }

        /**
         * Hashes the same name and order-independent label pairs used by {@link #equals(Object)}.
         *
         * @return hash code for this series identity
         */
        @Override
        public int hashCode() {
            return Objects.hash(name, labels);
        }
    }
    
    /**
     * Mirrors a child registry's supported metrics into the aggregate native registry.
     *
     * <p>Metric instances are shared, not copied, under registry-prefixed names. When
     * several children contribute the same qualified name, the first candidate owns
     * the aggregate entry. Later candidates remain available for promotion when that
     * owner withdraws; removing a non-owner leaves the exported metric unchanged.</p>
     *
     * <p>Callbacks reconcile the child's current registry contents rather than trusting
     * event payloads, since notifications can arrive out of order. Ownership changes,
     * contributed names and the stopped flag are guarded by
     * {@link WrapperMetricsServlet#nativeRegistryLock}.
     * Once stopped, this listener ignores callbacks already in flight.</p>
     */
    private final class CopyMetricRegistryListener implements MetricRegistryListener {

        private final MetricRegistry child;
        private final String name;
        private final Set<String> contributed = new HashSet<>();
        private boolean stopped;

        /**
         * Prepares a child registry for mirroring without registering the listener yet.
         *
         * @param child registry whose metrics remain the source of truth
         * @param name registry prefix applied before Prometheus name sanitization
         */
        private CopyMetricRegistryListener(MetricRegistry child, String name) {
            this.child = child;
            this.name = name;
        }
        
        /**
         * Registers for future changes and imports metrics replayed by the child registry.
         * If registration or replay fails, removes any partial contributions before
         * propagating the failure.
         *
         * @throws RuntimeException if listener registration or metric reconciliation fails
         * @throws LinkageError if registration or replay encounters incompatible metric classes
         */
        public void start() {
            try {
                child.addListener(this);
            } catch (RuntimeException | LinkageError failure) {
                stop();
                throw failure;
            }
        }
        
        /**
         * Detaches from the child and withdraws every contribution under the ownership
         * lock, promoting other candidates where necessary. Marks this listener stopped
         * so delayed callbacks cannot restore its contributions.
         */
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

        /**
         * Reconciles one child entry with its current aggregate ownership.
         *
         * <p>Absent or unsupported metrics withdraw this listener's candidate. Supported
         * metrics add or update it, replacing the aggregate instance only when this
         * listener owns the name. Repeated notifications for the same instance and
         * notifications received after stopping have no effect.</p>
         *
         * @param metricName unprefixed name used to read the child's current metric
         */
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

        /**
         * Withdraws this listener's candidate, promoting the next candidate only if the
         * departing entry owned the aggregate metric. Removes ownership bookkeeping
         * when no candidates remain.
         *
         * <p>The caller must hold {@link WrapperMetricsServlet#nativeRegistryLock}, and
         * this listener must have a candidate registered under the supplied name.</p>
         *
         * @param qualifiedName registry-prefixed name in the aggregate registry
         */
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

        /**
         * Namespaces a child metric without applying Prometheus name sanitization.
         *
         * @return aggregate registry name in {@code <registry>_<metric>} form
         */
        private String getMetricName(String metricName) {
            return name + "_" + metricName;
        }
    }
}

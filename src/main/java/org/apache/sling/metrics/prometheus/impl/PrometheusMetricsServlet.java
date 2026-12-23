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
import java.io.Serial;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import javax.servlet.Servlet;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import io.prometheus.client.Collector;
import io.prometheus.client.Collector.MetricFamilySamples;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.exporter.MetricsServlet;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.http.whiteboard.propertytypes.HttpWhiteboardContextSelect;
import org.osgi.service.http.whiteboard.propertytypes.HttpWhiteboardServletPattern;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Exposes the Sling reporting view and the default Prometheus registry at {@code /metrics}. */
@HttpWhiteboardServletPattern("/metrics")
@HttpWhiteboardContextSelect("(osgi.http.whiteboard.context.name=org.osgi.service.http)")
@Component(service = Servlet.class, name = "org.apache.sling.metrics.prometheus.impl.WrapperMetricsServlet")
@Designate(ocd = PrometheusMetricsServletConfiguration.class)
public class PrometheusMetricsServlet extends MetricsServlet {
    @Serial
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(PrometheusMetricsServlet.class);
    private static final AtomicLong LAST_COLLISION = new AtomicLong();
    private static final AtomicLong LAST_COLLECTION_FAILURE = new AtomicLong();
    private static final AtomicLong LAST_RESPONSE_FAILURE = new AtomicLong();
    private static final AtomicLong LAST_NATIVE_FAILURE_OVERFLOW = new AtomicLong();
    private static final long WARNING_INTERVAL = TimeUnit.MINUTES.toNanos(1);
    private static final int MAX_NATIVE_FAILURES = 256;
    private static final Map<NativeWarningKey, Long> NATIVE_FAILURES = new HashMap<>();
    private static final List<String> DERIVED_SUFFIXES = List.of("_total", "_count");

    private final transient BundleContext context;
    private final transient MetricsView view;

    /**
     * Binds the reporting view used for each scrape.
     * @param context this bundle's context, used to retain legacy unnamed registry prefixes
     * @param view source of metric readings
     * @throws IllegalArgumentException if either argument is null
     */
    @Activate
    public PrometheusMetricsServlet(BundleContext context, @Reference MetricsView view) {
        if (context == null || view == null) {
            throw new IllegalArgumentException("Bundle context and metrics view are required for Prometheus reporting");
        }
        this.context = context;
        this.view = view;
    }

    /** Collects all requested families before opening the response writer. */
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        String[] names = request.getParameterValues("name[]");
        Set<String> filter = names == null ? Collections.emptySet() : new HashSet<>(Arrays.asList(names));
        List<MetricFamilySamples> families;
        try {
            families = Collections.list(CollectorRegistry.defaultRegistry.filteredMetricFamilySamples(filter));
            for (MetricFamilySamples family : collectView()) {
                if (filter.isEmpty()) {
                    families.add(family);
                } else {
                    List<Sample> samples = family.samples.stream()
                            .filter(sample -> filter.contains(sample.name))
                            .toList();
                    if (samples.size() == family.samples.size()) {
                        families.add(family);
                    } else if (!samples.isEmpty()) {
                        families.add(new MetricFamilySamples(family.name, family.type, family.help, samples));
                    }
                }
            }
        } catch (RuntimeException | LinkageError e) {
            logScrapeFailure(LAST_COLLECTION_FAILURE, "Unable to collect Prometheus metrics", e);
            sendScrapeError(response);
            return;
        }
        try {
            new ScrapeResponse(families).write(request, response);
        } catch (IOException e) {
            LOG.debug("Unable to write the Prometheus metrics response", e);
            sendScrapeError(response);
        } catch (RuntimeException | LinkageError | ServletException e) {
            logScrapeFailure(LAST_RESPONSE_FAILURE, "Unable to render Prometheus metrics", e);
            sendScrapeError(response);
        }
    }

    List<MetricFamilySamples> collectView() {
        ViewScrape scrape = new ViewScrape();
        view.collect(scrape);
        scrape.publishReservations();
        return scrape.families;
    }

    private Optional<String> nativePrefix(ServiceReference<?> source) {
        Object name = source.getProperty(MetricSource.NAME);
        if (name instanceof String prefix) {
            return Optional.of(prefix);
        }
        // The legacy exporter used toString() for unnamed registries.
        Object registry = context.getService(source);
        if (registry == null) {
            LOG.debug("Registry service {} disappeared before its Prometheus prefix could be read",
                    source.getProperty(Constants.SERVICE_ID));
            return Optional.empty();
        }
        try {
            return Optional.of(registry.toString());
        } finally {
            context.ungetService(source);
        }
    }

    private static void sendScrapeError(HttpServletResponse response) {
        if (!response.isCommitted()) {
            try {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            } catch (IOException e) {
                LOG.debug("Unable to write the Prometheus error response", e);
            }
        }
    }

    private static MetricFamilySamples render(String prefix, MetricSource reading) {
        PrometheusSink sink = new PrometheusSink(prefix);
        reading.collect(sink);
        return sink.family();
    }

    private static boolean isAdapter(ServiceReference<?> source) {
        return source.getProperty(Constants.OBJECTCLASS) instanceof String[] types
                && Arrays.asList(types).contains(MetricSource.class.getName());
    }

    private static void warnCollision(String family, ServiceReference<?> source) {
        Object serviceId = source.getProperty(Constants.SERVICE_ID);
        if (shouldWarn(LAST_COLLISION)) {
            LOG.warn("Ignoring conflicting Prometheus family {} from service {} (repeat collisions logged at debug)",
                    family, serviceId);
        } else {
            LOG.debug("Ignoring conflicting Prometheus family {} from service {}", family, serviceId);
        }
    }

    private static boolean shouldWarn(AtomicLong lastWarning) {
        long now = System.nanoTime();
        long previous = lastWarning.get();
        return (previous == 0 || now - previous >= WARNING_INTERVAL)
                && lastWarning.compareAndSet(previous, now);
    }

    private static synchronized NativeWarning nativeWarning(NativeWarningKey key, long now) {
        Long previous = NATIVE_FAILURES.get(key);
        if (previous != null && now - previous < WARNING_INTERVAL) {
            return NativeWarning.REPEAT;
        }
        if (previous == null && NATIVE_FAILURES.size() >= MAX_NATIVE_FAILURES) {
            NATIVE_FAILURES.values().removeIf(timestamp -> now - timestamp >= WARNING_INTERVAL);
            if (NATIVE_FAILURES.size() >= MAX_NATIVE_FAILURES) {
                return NativeWarning.OVERFLOW;
            }
        }
        NATIVE_FAILURES.put(key, now);
        return NativeWarning.FIRST;
    }

    private static void logScrapeFailure(AtomicLong lastWarning, String message, Throwable failure) {
        if (shouldWarn(lastWarning)) {
            LOG.warn(message, failure);
        } else {
            LOG.debug(message, failure);
        }
    }

    /**
     * Applies view precedence without letting a derived sample name replace a different
     * native instrument. Native readings are indexed only when a projection needs them;
     * a contested native gauge is evaluated at most once.
     */
    private final class ViewScrape implements MetricsView.Reader {
        private final List<MetricFamilySamples> families = new ArrayList<>();
        private final Set<String> familyNames = new HashSet<>();
        private final Set<SeriesKey> emitted = new HashSet<>();
        private final Map<ServiceReference<?>, Optional<String>> unnamedPrefixes = new HashMap<>();
        private final Map<ReadingKey, Optional<MetricFamilySamples>> nativeFamilies = new HashMap<>();
        private final Map<String, MetricFamilySamples> reservedNativeFamilies = new LinkedHashMap<>();
        private Map<String, List<NativeReading>> nativeClaims;

        /** {@inheritDoc} */
        @Override
        public boolean needsRates() {
            return false;
        }

        /** {@inheritDoc} */
        @Override
        public boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading) {
            boolean adapter = isAdapter(source);
            Optional<String> prefix = prefix(registry, source, adapter);
            if (prefix.isEmpty()) {
                return false;
            }
            // A missing entry has not been evaluated; an empty entry records a failed render.
            Optional<MetricFamilySamples> cached = adapter ? null : nativeFamilies.get(new ReadingKey(source, name));
            MetricFamilySamples family = cached == null ? render(prefix.get(), reading) : cached.orElse(null);
            if (family == null) {
                return false;
            }
            if (!publish(family, sample -> adapter && claimedByDifferentNativeFamily(family, sample))) {
                warnCollision(family.name, source);
                return false;
            }
            return true;
        }

        private boolean publish(MetricFamilySamples family, Predicate<Sample> sampleReserved) {
            Set<SeriesKey> keys = new HashSet<>();
            if (familyNames.contains(family.name) || family.samples.stream().anyMatch(sample -> {
                SeriesKey key = SeriesKey.from(sample);
                return emitted.contains(key) || !keys.add(key) || sampleReserved.test(sample);
            })) {
                return false;
            }
            emitted.addAll(keys);
            familyNames.add(family.name);
            families.add(family);
            return true;
        }

        private void publishReservations() {
            // A registry can remove a captured instrument before the view reaches its native pass.
            reservedNativeFamilies.values().forEach(family -> publish(family, sample -> false));
        }

        private Optional<String> prefix(String registry, ServiceReference<?> source, boolean adapter) {
            if (!registry.isEmpty()) {
                return Optional.of(registry);
            }
            if (adapter) {
                LOG.debug("No legacy Prometheus prefix for unnamed metric source {}",
                        source.getProperty(Constants.SERVICE_ID));
                return Optional.empty();
            }
            return unnamedPrefixes.computeIfAbsent(source, PrometheusMetricsServlet.this::nativePrefix);
        }

        private Optional<MetricFamilySamples> readNative(NativeReading nativeReading) {
            return nativeFamilies.computeIfAbsent(nativeReading.key(), ignored -> {
                try {
                    return Optional.ofNullable(render(nativeReading.prefix(), nativeReading.reading()));
                } catch (RuntimeException | LinkageError e) {
                    String metric = Collector.sanitizeMetricName(nativeReading.prefix() + "_" + nativeReading.key().name());
                    long serviceId = (Long) nativeReading.key().source().getProperty(Constants.SERVICE_ID);
                    NativeWarning warning =
                            nativeWarning(new NativeWarningKey(serviceId, nativeReading.key().name()), System.nanoTime());
                    if (warning == NativeWarning.FIRST) {
                        LOG.warn("Unable to render conflicting native metric {} from service {}", metric, serviceId, e);
                    } else {
                        if (warning == NativeWarning.OVERFLOW && shouldWarn(LAST_NATIVE_FAILURE_OVERFLOW)) {
                            LOG.warn("Too many conflicting native metric failures; additional failures logged at debug");
                        }
                        LOG.debug("Unable to render conflicting native metric {} from service {}", metric, serviceId, e);
                    }
                    return Optional.empty();
                }
            });
        }

        private boolean claimedByDifferentNativeFamily(MetricFamilySamples family, Sample sample) {
            if (!sample.labelNames.isEmpty()) {
                return false;
            }
            if (nativeClaims == null) {
                nativeClaims = indexNativeReadings();
            }
            if (hasNativeClaim(family, sample.name, sample.name)) {
                return true;
            }
            for (String suffix : DERIVED_SUFFIXES) {
                if (sample.name.endsWith(suffix)
                        && hasNativeClaim(family, sample.name, sample.name.substring(0, sample.name.length() - suffix.length()))) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasNativeClaim(MetricFamilySamples family, String sampleName, String baseName) {
            for (NativeReading candidate : nativeClaims.getOrDefault(baseName, List.of())) {
                // A reading with the same base name can only conflict if its rendered family differs.
                if (baseName.equals(family.name)
                        || family.type == Collector.Type.COUNTER && (baseName + "_total").equals(family.name)) {
                    continue;
                }
                MetricFamilySamples nativeFamily = readNative(candidate).orElse(null);
                if (nativeFamily != null && !familyNames.contains(nativeFamily.name)
                        && !family.name.equals(nativeFamily.name)
                        && nativeFamily.samples.stream()
                                .anyMatch(sample -> sample.labelNames.isEmpty() && sampleName.equals(sample.name))) {
                    reservedNativeFamilies.putIfAbsent(nativeFamily.name, nativeFamily);
                    return true;
                }
            }
            return false;
        }

        /** Captures native instrument identities without evaluating their readings. */
        private Map<String, List<NativeReading>> indexNativeReadings() {
            Map<String, List<NativeReading>> claims = new HashMap<>();
            view.collect(new MetricsView.Reader() {
                /** {@inheritDoc} */
                @Override
                public boolean needsRates() {
                    return false;
                }

                /** {@inheritDoc} */
                @Override
                public boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading) {
                    if (isAdapter(source)) {
                        return false;
                    }
                    return prefix(registry, source, false).map(value -> {
                        String base = Collector.sanitizeMetricName(value + "_" + name);
                        claims.computeIfAbsent(base, ignored -> new ArrayList<>())
                                .add(new NativeReading(new ReadingKey(source, name), value, reading));
                        return true;
                    }).orElse(false);
                }
            });
            return claims;
        }
    }

    private record ReadingKey(ServiceReference<?> source, String name) {}

    private record NativeWarningKey(long serviceId, String name) {}

    private enum NativeWarning {
        FIRST, REPEAT, OVERFLOW
    }

    private record NativeReading(ReadingKey key, String prefix, MetricSource reading) {}

    private record SeriesKey(String name, Map<String, String> labels) {
        private static SeriesKey from(Sample sample) {
            Map<String, String> labels = new HashMap<>();
            for (int i = 0; i < sample.labelNames.size(); i++) {
                labels.put(sample.labelNames.get(i), sample.labelValues.get(i));
            }
            return new SeriesKey(sample.name, labels);
        }
    }

    /** Writes pre-collected families using simpleclient's content negotiation and serialization. */
    private static final class ScrapeResponse extends MetricsServlet {
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * Binds response rendering to one scrape without invoking collectors again.
         * @param families already-filtered families to expose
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
         * Writes the scrape using the request's negotiated format.
         * @param request original scrape request
         * @param response destination for the metric families
         * @throws ServletException if the delegated servlet cannot process the request
         * @throws IOException if the response cannot be written
         */
        private void write(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException {
            super.doGet(request, response);
        }
    }
}

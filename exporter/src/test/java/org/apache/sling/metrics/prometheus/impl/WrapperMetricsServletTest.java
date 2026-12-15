/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.impl;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.MetricRegistryListener;
import io.prometheus.client.Collector;
import io.prometheus.client.Collector.MetricFamilySamples;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import io.prometheus.client.Collector.Type;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.dropwizard.DropwizardExports;
import io.prometheus.client.exporter.common.TextFormat;
import org.junit.Assert;
import org.junit.Test;

/** Tests mixed-version scrape assembly in {@link WrapperMetricsServlet}. */
public class WrapperMetricsServletTest {
    /** A failed extension or cross-family collision must not hide native or unrelated metrics. */
    @Test
    public void preservesNativeSeriesWhenAnotherFamilyOrCollectorFails() throws Exception {
        MetricRegistry registry = new MetricRegistry();
        registry.counter("oak_latency_count").inc(7);
        registry.counter("oak_operations").inc(3);
        registry.timer("oak_document_find").update(1, TimeUnit.SECONDS);
        Collector nativeExports = new DropwizardExports(registry);
        Collector failing = new Collector() {
            @Override
            public List<MetricFamilySamples> collect() {
                throw new IllegalStateException("test collector unavailable");
            }
        };
        Collector healthy = fixed(List.of(
                new MetricFamilySamples("oak_latency", Type.SUMMARY, "latency",
                        List.of(sample("oak_latency_count", 42))),
                new MetricFamilySamples("oak_document_find_count", Type.GAUGE, "collision",
                        List.of(sample("oak_document_find_count", 42))),
                new MetricFamilySamples("oak_operations", Type.GAUGE, "operations",
                        List.of(sample("oak_operations", 11))),
                new MetricFamilySamples("oak_ready", Type.GAUGE, "ready", List.of(sample("oak_ready", 1)))));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();

        try (StringWriter text = new StringWriter()) {
            TextFormat.write004(text,
                    Collections.enumeration(servlet.collectFamilies(nativeExports, List.of(failing, healthy))));
            String scrape = text.toString();
            Assert.assertEquals(1, scrape.lines().filter(line -> line.startsWith("oak_latency_count ")).count());
            Assert.assertEquals(1, scrape.lines().filter(line -> line.startsWith("oak_document_find_count ")).count());
            Assert.assertTrue(scrape.contains("oak_latency_count 7.0\n"));
            Assert.assertTrue(scrape.contains("oak_document_find_count 1.0\n"));
            Assert.assertTrue(scrape.contains("oak_operations 11.0\n"));
            Assert.assertTrue(scrape.contains("oak_ready 1.0\n"));
        } finally {
            servlet.deactivate();
        }
    }

    /** The servlet uses the legacy collector's output directly when there is no extension. */
    @Test
    public void returnsNativeCollectionDirectlyWithoutExtensions() {
        List<MetricFamilySamples> nativeFamilies = List.of(
                new MetricFamilySamples("native", Type.GAUGE, "native", List.of(sample("native", 7))));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            Assert.assertSame(nativeFamilies, servlet.collectFamilies(fixed(nativeFamilies), List.of()));
        } finally {
            servlet.deactivate();
        }
    }

    /** Bound registries export existing and live metrics, then stop contributing when unbound. */
    @Test
    public void tracksNativeMetricAdditionsAndRemovalsAcrossRegistryBindings() {
        MetricRegistry registry = new MetricRegistry();
        MetricRegistry unnamed = new MetricRegistry() {
            @Override
            public String toString() {
                return "unnamed_producer";
            }
        };
        registry.register("ready", (Gauge<Integer>) () -> 9);
        unnamed.counter("requests").inc(11);
        Map<String, Object> properties = Map.of("name", "native_producer");
        CollectorRegistry exposition = CollectorRegistry.defaultRegistry;
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            servlet.bindMetricRegistry(registry, properties);
            servlet.bindMetricRegistry(unnamed, Map.of());
            registry.counter("requests").inc(7);
            registry.histogram("sizes").update(10);
            registry.meter("events").mark(3);
            registry.timer("latency").update(1, TimeUnit.SECONDS);

            Map<String, String> samples = Map.of(
                    "ready", "native_producer_ready",
                    "requests", "native_producer_requests",
                    "sizes", "native_producer_sizes_count",
                    "events", "native_producer_events_total",
                    "latency", "native_producer_latency_count");
            Assert.assertEquals(9.0, exposition.getSampleValue(samples.get("ready")), 0);
            Assert.assertEquals(7.0, exposition.getSampleValue(samples.get("requests")), 0);
            Assert.assertEquals(1.0, exposition.getSampleValue(samples.get("sizes")), 0);
            Assert.assertEquals(3.0, exposition.getSampleValue(samples.get("events")), 0);
            Assert.assertEquals(1.0, exposition.getSampleValue(samples.get("latency")), 0);
            Assert.assertEquals(11.0, exposition.getSampleValue("unnamed_producer_requests"), 0);

            samples.forEach((metric, series) -> {
                Assert.assertTrue(registry.remove(metric));
                Assert.assertNull(series, exposition.getSampleValue(series));
            });
            registry.counter("requests").inc(5);
            Assert.assertEquals(5.0, exposition.getSampleValue(samples.get("requests")), 0);

            servlet.unbindMetricRegistry(registry, properties);
            servlet.unbindMetricRegistry(registry, properties);
            registry.counter("after_unbind").inc();
            Assert.assertNull(exposition.getSampleValue(samples.get("requests")));
            Assert.assertNull(exposition.getSampleValue("native_producer_after_unbind"));
            Assert.assertEquals(11.0, exposition.getSampleValue("unnamed_producer_requests"), 0);
        } finally {
            servlet.unbindMetricRegistry(registry, properties);
            servlet.unbindMetricRegistry(unnamed, Map.of());
            servlet.deactivate();
        }
    }

    /** Removing a duplicate leaves the winner intact; removing the winner promotes the next candidate. */
    @Test
    public void preservesOwnershipAndPromotesDuplicates() {
        MetricRegistry first = new MetricRegistry();
        MetricRegistry second = new MetricRegistry();
        first.counter("requests").inc(7);
        second.counter("requests").inc(9);
        second.counter("other").inc(13);
        Map<String, Object> properties = Map.of("name", "duplicate");
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        CollectorRegistry exposition = CollectorRegistry.defaultRegistry;
        try {
            servlet.bindMetricRegistry(first, properties);
            servlet.bindMetricRegistry(second, properties);
            Assert.assertEquals(7, exposition.getSampleValue("duplicate_requests"), 0);
            Assert.assertEquals(13, exposition.getSampleValue("duplicate_other"), 0);
            second.remove("requests");
            Assert.assertEquals(7, exposition.getSampleValue("duplicate_requests"), 0);
            servlet.unbindMetricRegistry(second, properties);
            Assert.assertEquals(7, exposition.getSampleValue("duplicate_requests"), 0);
            Assert.assertNull(exposition.getSampleValue("duplicate_other"));
            servlet.bindMetricRegistry(second, properties);
            second.counter("requests").inc(11);
            Assert.assertEquals(7, exposition.getSampleValue("duplicate_requests"), 0);
            first.remove("requests");
            Assert.assertEquals(11, exposition.getSampleValue("duplicate_requests"), 0);
            first.counter("requests").inc(17);
            servlet.unbindMetricRegistry(second, properties);
            Assert.assertEquals(17, exposition.getSampleValue("duplicate_requests"), 0);
        } finally {
            servlet.unbindMetricRegistry(second, properties);
            servlet.unbindMetricRegistry(first, properties);
            servlet.deactivate();
        }
    }

    /** A delayed removal notification must not erase a replacement registered under the same name. */
    @Test
    public void retainsReplacementAfterDelayedRemovalNotification() throws Exception {
        MetricRegistry registry = new MetricRegistry();
        registry.counter("requests").inc(7);
        registry.counter("unrelated").inc(13);
        CountDownLatch removed = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        registry.addListener(new MetricRegistryListener.Base() {
            @Override
            public void onCounterRemoved(String name) {
                if ("requests".equals(name)) {
                    removed.countDown();
                    try {
                        Assert.assertTrue("Timed out waiting to deliver removal", resume.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted waiting to deliver removal", e);
                    }
                }
            }
        });
        Map<String, Object> properties = Map.of("name", "replacement");
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        FutureTask<Boolean> removal = new FutureTask<>(() -> registry.remove("requests"));
        Thread remover = new Thread(removal, "metric-removal");
        try {
            servlet.bindMetricRegistry(registry, properties);
            remover.start();
            Assert.assertTrue("Original counter was not removed", removed.await(5, TimeUnit.SECONDS));
            Counter replacement = new Counter();
            replacement.inc(11);
            registry.register("requests", replacement);
            resume.countDown();
            Assert.assertTrue(removal.get(5, TimeUnit.SECONDS));
            Assert.assertEquals(Double.valueOf(11), CollectorRegistry.defaultRegistry.getSampleValue("replacement_requests"));
            Assert.assertEquals(Double.valueOf(13), CollectorRegistry.defaultRegistry.getSampleValue("replacement_unrelated"));
        } finally {
            resume.countDown();
            try {
                remover.join(TimeUnit.SECONDS.toMillis(10));
                Assert.assertFalse("Removal thread did not finish", remover.isAlive());
            } finally {
                servlet.unbindMetricRegistry(registry, properties);
                servlet.deactivate();
            }
        }
    }

    /** Extension precedence compares complete label sets, irrespective of label ordering. */
    @Test
    public void rejectsDuplicateExtensionSamplesWithoutHidingOtherLabelSets() {
        Sample first = new Sample("operations_count", List.of("site", "role"), List.of("a", "author"), 1);
        Sample reordered = new Sample("operations_count", List.of("role", "site"), List.of("author", "a"), 2);
        Sample distinct = new Sample("operations_count", List.of("role", "site"), List.of("author", "b"), 3);
        Collector preferred = fixed(List.of(new MetricFamilySamples("operations", Type.SUMMARY, "operations",
                List.of(first))));
        Collector other = fixed(List.of(
                new MetricFamilySamples("operations", Type.SUMMARY, "shadowed", List.of(distinct)),
                new MetricFamilySamples("alias", Type.GAUGE, "duplicate labels", List.of(reordered)),
                new MetricFamilySamples("repeated", Type.GAUGE, "duplicate samples",
                        List.of(sample("repeated", 4), sample("repeated", 5))),
                new MetricFamilySamples("operations_count", Type.GAUGE, "distinct labels", List.of(distinct))));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            List<MetricFamilySamples> families = servlet.collectFamilies(fixed(List.of()), List.of(preferred, other));
            Assert.assertEquals(2, families.size());
            Assert.assertEquals("operations", families.get(0).name);
            Assert.assertEquals(List.of(first), families.get(0).samples);
            Assert.assertEquals("operations_count", families.get(1).name);
            Assert.assertEquals(List.of(distinct), families.get(1).samples);
        } finally {
            servlet.deactivate();
        }
    }

    /** Extensions can override a native family, but cannot take a quantile by using a different family name. */
    @Test
    public void preservesExtensionPrecedenceWithView() {
        MetricFamilySamples extension = new MetricFamilySamples("oak_operations", Type.GAUGE, "extension",
                List.of(sample("oak_operations", 11)));
        MetricFamilySamples nativeFamily = new MetricFamilySamples("oak_operations", Type.GAUGE, "native",
                List.of(sample("oak_operations", 3)));
        Sample quantile = new Sample("oak_latency", List.of("quantile"), List.of("0.5"), 4);
        MetricFamilySamples summary = new MetricFamilySamples("oak_latency", Type.SUMMARY, "native",
                List.of(quantile, sample("oak_latency_count", 1), sample("oak_latency_sum", 4)));
        MetricFamilySamples alias = new MetricFamilySamples("latency_alias", Type.GAUGE, "extension",
                List.of(new Sample("oak_latency", List.of("quantile"), List.of("0.5"), 99)));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            Assert.assertEquals(List.of(extension, summary),
                    servlet.collectView(List.of(fixed(List.of(extension, alias))), (names, offer) -> {
                        Assert.assertTrue(offer.test("oak_operations", () -> nativeFamily));
                        Assert.assertTrue(offer.test("oak_latency", () -> summary));
                    }));
        } finally {
            servlet.deactivate();
        }
    }

    /** Only a renderable native gauge reserves its sample, and the scrape never reads it twice. */
    @Test
    public void resolvesContestedGaugeOnlyOncePerScrape() {
        AtomicInteger reads = new AtomicInteger();
        AtomicReference<Object> value = new AtomicReference<>("not numeric");
        MetricRegistry registry = new MetricRegistry();
        registry.register("latency_count", (Gauge<Object>) () -> {
            reads.incrementAndGet();
            return value.get();
        });
        Map<String, Object> properties = Map.of("name", "oak");
        MetricFamilySamples summary = new MetricFamilySamples("oak_latency", Type.SUMMARY, "projected",
                List.of(sample("oak_latency_count", 19)));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            servlet.bindMetricRegistry(registry, properties);
            Assert.assertEquals(List.of(summary), servlet.collectView(List.of(), (names, offer) -> {
                Assert.assertTrue(offer.test(null, () -> summary));
                Assert.assertFalse(offer.test("oak_latency_count", () -> {
                    throw new AssertionError("Native gauge was already evaluated");
                }));
            }));
            Assert.assertEquals(1, reads.get());

            value.set(7);
            List<MetricFamilySamples> families = servlet.collectView(List.of(), (names, offer) -> {
                registry.remove("latency_count");
                Assert.assertFalse(offer.test(null, () -> summary));
            });
            Assert.assertEquals(1, families.size());
            Assert.assertEquals(List.of(sample("oak_latency_count", 7)), families.get(0).samples);
            Assert.assertEquals(2, reads.get());
        } finally {
            servlet.unbindMetricRegistry(registry, properties);
            servlet.deactivate();
        }
    }

    /** An unexpected collector failure must not complete a shared scrape with partial results. */
    @Test
    public void propagatesSharedViewFailureAfterPartialCollection() {
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            IllegalStateException failure = new IllegalStateException("test view failure");
            Assert.assertSame(failure, Assert.assertThrows(IllegalStateException.class,
                    () -> servlet.collectView(List.of(), (names, offer) -> {
                        offer.test(null, () -> new MetricFamilySamples("partial", Type.GAUGE, "test",
                                List.of(sample("partial", 1))));
                        throw failure;
                    })));
        } finally {
            servlet.deactivate();
        }
    }

    /** A collection failure must return an error without starting the metrics response. */
    @Test
    public void failsBeforeOpeningTheScrapeResponse() {
        IllegalStateException failure = new IllegalStateException("test collection failure");
        AtomicBoolean fail = new AtomicBoolean();
        Collector collector = new Collector() {
            @Override
            public List<MetricFamilySamples> collect() {
                if (fail.get()) {
                    throw failure;
                }

                return List.of(new MetricFamilySamples("test_metric", Type.GAUGE, "test",
                        List.of(sample("test_metric", 1))));
            }
        };
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> null);
        AtomicInteger status = new AtomicInteger();
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) -> {
                    if ("sendError".equals(method.getName())) {
                        status.set((Integer) args[0]);
                        return null;
                    }
                    if ("isCommitted".equals(method.getName())) {
                        return false;
                    }
                    throw new AssertionError("Unexpected response call: " + method.getName());
                });
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        boolean registered = false;
        try {
            CollectorRegistry.defaultRegistry.register(collector);
            registered = true;
            fail.set(true);
            servlet.doGet(request, response);
            Assert.assertEquals(500, status.get());

            fail.set(false);
            status.set(0);
            servlet.bindViewCollector((prefixes, accept) -> {
                throw failure;
            });
            servlet.doGet(request, response);
            Assert.assertEquals(500, status.get());
        } finally {
            try {
                if (registered) {
                    CollectorRegistry.defaultRegistry.unregister(collector);
                }
            } finally {
                servlet.deactivate();
            }
        }

    }

    /** A write failure cannot send a second status once the response has been committed. */
    @Test
    public void doesNotSendErrorAfterCommittedWriteFailure() {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> null);
        AtomicBoolean attemptedWrite = new AtomicBoolean();
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setContentType":
                        case "setStatus":
                        case "setHeader":
                            return null;
                        case "getWriter":
                            attemptedWrite.set(true);
                            throw new IOException("test write failure");
                        case "isCommitted":
                            return true;
                        default:
                            throw new AssertionError("Unexpected response call: " + method.getName());
                    }
                });
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            servlet.doGet(request, response);
            Assert.assertTrue(attemptedWrite.get());
        } finally {
            servlet.deactivate();
        }
    }

    /** A listener that fails after replaying metrics must not leave native claims or a view prefix. */
    @Test
    public void rollsBackPartiallyBoundRegistry() {
        IllegalStateException failure = new IllegalStateException("test registry bind failure");
        MetricRegistry registry = new MetricRegistry() {
            @Override
            public void addListener(MetricRegistryListener listener) {
                super.addListener(listener);
                throw failure;
            }
        };
        registry.counter("ready").inc();
        Map<String, Object> properties = Map.of("name", "failed", "service.id", 23L);
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            Assert.assertSame(failure, Assert.assertThrows(IllegalStateException.class,
                    () -> servlet.bindMetricRegistry(registry, properties)));
            registry.counter("late").inc();
            Assert.assertNull(CollectorRegistry.defaultRegistry.getSampleValue("failed_ready"));
            Assert.assertNull(CollectorRegistry.defaultRegistry.getSampleValue("failed_late"));
            servlet.collectView(List.of(), (prefixes, accept) -> Assert.assertFalse(prefixes.containsKey(23L)));
        } finally {
            servlet.deactivate();
        }
    }

    /** A successful scrape preserves filtering and the installed servlet's content negotiation. */
    @Test
    public void servesFilteredScrapeInTheRequestedFormat() throws Exception {
        class DescribedCollector extends Collector implements Collector.Describable {
            @Override
            public List<MetricFamilySamples> collect() {
                return List.of(
                        new MetricFamilySamples("filtered_included", Type.GAUGE, "test",
                                new ArrayList<>(List.of(sample("filtered_included", 7)))),
                        new MetricFamilySamples("filtered_excluded", Type.GAUGE, "test",
                                new ArrayList<>(List.of(sample("filtered_excluded", 9)))));
            }

            @Override
            public List<MetricFamilySamples> describe() {
                return collect();
            }
        }
        Collector described = new DescribedCollector().register();
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        StringWriter text = new StringWriter();
        AtomicReference<String> contentType = new AtomicReference<>();
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> {
                    if ("getParameterValues".equals(method.getName())) {
                        return new String[] {"filtered_included"};
                    }
                    return "getHeader".equals(method.getName()) ? "application/openmetrics-text" : null;
                });
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) -> {
                    if ("getWriter".equals(method.getName())) {
                        return new PrintWriter(text);
                    }
                    if ("setContentType".equals(method.getName())) {
                        contentType.set((String) args[0]);
                    }
                    return null;
                });
        try {
            servlet.doGet(request, response);
            boolean negotiates = Arrays.stream(TextFormat.class.getMethods())
                    .anyMatch(method -> "chooseContentType".equals(method.getName()));
            Assert.assertEquals(negotiates, contentType.get().startsWith("application/openmetrics-text"));
            Assert.assertTrue(text.toString().contains("filtered_included 7.0"));
            Assert.assertFalse(text.toString().contains("filtered_excluded"));
        } finally {
            CollectorRegistry.defaultRegistry.unregister(described);
            servlet.deactivate();
        }
    }

    /** A preferred meter keeps the same name when simpleclient normalizes counter families. */
    @Test
    public void preservesMeterPrecedenceAcrossFamilyNamingConventions() {
        MetricRegistry registry = new MetricRegistry();
        registry.meter("events").mark(7);
        Map<String, Object> properties = Map.of("name", "oak");
        MetricFamilySamples projection = new MetricFamilySamples("oak_events_total", Type.COUNTER, "preferred",
                List.of(sample("oak_events_total", 11)));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            servlet.bindMetricRegistry(registry, properties);
            Assert.assertEquals(List.of(projection), servlet.collectView(List.of(), (names, offer) -> {
                Assert.assertTrue(offer.test(null, () -> projection));
            }));
        } finally {
            servlet.unbindMetricRegistry(registry, properties);
            servlet.deactivate();
        }
    }

    private static Sample sample(String name, double value) {
        return new Sample(name, List.of(), List.of(), value);
    }

    private static Collector fixed(List<MetricFamilySamples> families) {
        return new Collector() {
            @Override
            public List<MetricFamilySamples> collect() {
                return families;
            }
        };
    }
}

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

import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.codahale.metrics.Gauge;
import com.codahale.metrics.MetricRegistry;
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

    /** Existing extensions still override a native family reported through the shared view. */
    @Test
    public void preservesExtensionPrecedenceWithView() {
        MetricFamilySamples extension = new MetricFamilySamples("oak_operations", Type.GAUGE, "extension",
                List.of(sample("oak_operations", 11)));
        MetricFamilySamples nativeFamily = new MetricFamilySamples("oak_operations", Type.GAUGE, "native",
                List.of(sample("oak_operations", 3)));
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        try {
            Assert.assertEquals(List.of(extension), servlet.collectView(List.of(fixed(List.of(extension))),
                    (names, offer) -> Assert.assertTrue(offer.test("oak_operations", () -> nativeFamily))));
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

    /** A collector failure must reach the container before the servlet commits a response. */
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
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) -> {
                    throw new AssertionError("Unexpected response call: " + method.getName());
                });
        WrapperMetricsServlet servlet = new WrapperMetricsServlet();
        CollectorRegistry.defaultRegistry.register(collector);
        try {
            fail.set(true);
            Assert.assertSame(failure, Assert.assertThrows(ServletException.class,
                    () -> servlet.doGet(request, response)).getCause());
        } finally {
            CollectorRegistry.defaultRegistry.unregister(collector);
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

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
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import io.prometheus.client.exporter.common.TextFormat;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.junit.Assert;
import org.junit.Test;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;

/** Tests scrape assembly and response handling in {@link PrometheusMetricsServlet}. */
public class PrometheusMetricsServletTest {
    /** A sanitized name collision rejects a family and lets the view try another reading. */
    @Test
    public void rejectsConflictsAndUnrenderableReadings() {
        ServiceReference<?> source = namedSource();
        ServiceReference<?> other = namedSource();
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            Assert.assertFalse(reader.needsRates());
            Assert.assertTrue(reader.accept("sling", source, "a.b", counter("a.b", 1)));
            Assert.assertFalse(reader.accept("sling", source, "a-b", counter("a-b", 2)));
            Assert.assertFalse(reader.accept("oak", source, "requests",
                    sink -> sink.gauge("requests", "gauge", () -> "unrenderable")));
            Assert.assertTrue(reader.accept("oak", other, "requests", counter("requests", 3)));
        });
        var families = servlet.collectView();
        Assert.assertEquals(2, families.size());
        Assert.assertEquals("sling_a_b", families.get(0).name);
        Assert.assertEquals(3.0, families.get(1).samples.get(0).value, 0);
    }

    /** Preserves explicit blank and legacy unnamed prefixes without holding a registry service. */
    @Test
    public void preservesLegacyPrefixes() {
        ServiceReference<?> unnamed = proxy(ServiceReference.class, (p, method, args) -> null);
        ServiceReference<?> blank = proxy(ServiceReference.class, (p, method, args) -> " ");
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger releases = new AtomicInteger();
        BundleContext context = proxy(BundleContext.class, (p, method, args) -> switch (method.getName()) {
            case "getService" -> {
                Assert.assertSame(unnamed, args[0]);
                gets.incrementAndGet();
                yield "legacy.producer";
            }
            case "ungetService" -> {
                Assert.assertSame(unnamed, args[0]);
                releases.incrementAndGet();
                yield true;
            }
            default -> throw new AssertionError(method.getName());
        });
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context, reader -> {
            reader.accept("", unnamed, "requests", counter("requests", 1));
            reader.accept("", unnamed, "errors", counter("errors", 2));
            reader.accept("", blank, "requests", counter("requests", 3));
        });
        var families = servlet.collectView();
        Assert.assertEquals("legacy_producer_requests", families.get(0).name);
        Assert.assertEquals("__requests", families.get(2).name);
        Assert.assertEquals(1, gets.get());
        Assert.assertEquals(1, releases.get());
    }

    /** A native gauge removed when evaluated still owns its captured series for that scrape. */
    @Test
    public void emitsContestedGaugeRemovedDuringCollection() {
        ServiceReference<?> adapter = proxy(ServiceReference.class, (p, method, args) ->
                Constants.OBJECTCLASS.equals(args[0]) ? new String[] {MetricSource.class.getName()} : 1L);
        ServiceReference<?> nativeRegistry = namedSource();
        MetricSource.Distribution distribution = proxy(MetricSource.Distribution.class,
                (p, method, args) -> OptionalDouble.empty());
        AtomicBoolean present = new AtomicBoolean(true);
        AtomicInteger evaluations = new AtomicInteger();
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            reader.accept("oak", adapter, "duration",
                    sink -> sink.histogram("duration", "histogram", 2, distribution));
            if (present.get()) {
                reader.accept("oak", nativeRegistry, "duration_count",
                        sink -> sink.gauge("duration_count", "gauge", () -> {
                            evaluations.incrementAndGet();
                            present.set(false);
                            return 31;
                        }));
            }
        });
        var first = servlet.collectView();
        Assert.assertEquals(1, first.size());
        Assert.assertEquals("oak_duration_count", first.get(0).name);
        Assert.assertEquals(31.0, first.get(0).samples.get(0).value, 0);
        Assert.assertEquals(1, evaluations.get());

        var second = servlet.collectView();
        Assert.assertEquals(1, second.size());
        Assert.assertEquals("oak_duration", second.get(0).name);
        Assert.assertEquals(2.0, second.get(0).samples.get(0).value, 0);
    }

    /** A successful reservation is reused when the native instrument remains registered. */
    @Test
    public void reusesSuccessfulNativeReservation() {
        ServiceReference<?> adapter = proxy(ServiceReference.class, (p, method, args) ->
                Constants.OBJECTCLASS.equals(args[0]) ? new String[] {MetricSource.class.getName()} : 1L);
        ServiceReference<?> nativeRegistry = namedSource();
        MetricSource.Distribution distribution = proxy(MetricSource.Distribution.class,
                (p, method, args) -> OptionalDouble.empty());
        AtomicInteger evaluations = new AtomicInteger();
        MetricSource gauge = sink -> sink.gauge("duration_count", "gauge", () -> {
            evaluations.incrementAndGet();
            return 31;
        });
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            Assert.assertFalse(reader.accept("oak", adapter, "duration",
                    sink -> sink.histogram("duration", "histogram", 2, distribution)));
            Assert.assertTrue(reader.accept("oak", nativeRegistry, "duration_count", gauge));
        });

        var families = servlet.collectView();
        Assert.assertEquals(1, evaluations.get());
        Assert.assertEquals(1, families.size());
        Assert.assertEquals("oak_duration_count", families.get(0).name);
        Assert.assertEquals(31.0, families.get(0).samples.get(0).value, 0);
    }

    /** A failed reservation is not retried and does not prevent a healthy fallback. */
    @Test
    public void doesNotRetryFailedNativeReservation() {
        ServiceReference<?> adapter = proxy(ServiceReference.class, (p, method, args) ->
                Constants.OBJECTCLASS.equals(args[0]) ? new String[] {MetricSource.class.getName()} : 1L);
        ServiceReference<?> nativeRegistry = namedSource();
        ServiceReference<?> fallback = proxy(ServiceReference.class, (p, method, args) ->
                Constants.SERVICE_ID.equals(args[0]) ? 2L : null);
        AtomicInteger evaluations = new AtomicInteger();
        MetricSource broken = sink -> {
            evaluations.incrementAndGet();
            throw new IllegalStateException("test native render failure");
        };
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            reader.accept("oak", adapter, "requests_total", sink -> sink.gauge("requests_total", "gauge", () -> 4));
            if (!reader.accept("oak", nativeRegistry, "requests", broken)) {
                reader.accept("oak", fallback, "requests", sink -> sink.gauge("requests", "gauge", () -> 7));
            }
        });

        var families = servlet.collectView();
        Assert.assertEquals(1, evaluations.get());
        Assert.assertEquals(2, families.size());
        Assert.assertEquals("oak_requests_total", families.get(0).name);
        Assert.assertEquals(4.0, families.get(0).samples.get(0).value, 0);
        Assert.assertEquals("oak_requests", families.get(1).name);
        Assert.assertEquals(7.0, families.get(1).samples.get(0).value, 0);
    }

    /** A failing collection must not open the response writer or publish partial metrics. */
    @Test
    public void failsBeforeOpeningTheScrapeResponse() {
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            reader.accept("sling", namedSource(), "partial", counter("partial", 1));
            throw new IllegalStateException("test collection failure");
        });
        AtomicInteger status = new AtomicInteger();
        HttpServletResponse response = proxy(HttpServletResponse.class, (p, method, args) -> switch (method.getName()) {
            case "sendError" -> {
                status.set((Integer) args[0]);
                yield null;
            }
            case "isCommitted" -> false;
            default -> throw new AssertionError(method.getName());
        });
        servlet.doGet(request(null), response);
        Assert.assertEquals(500, status.get());
    }

    /** A failed write must not send a second status after the response was committed. */
    @Test
    public void doesNotSendErrorAfterCommittedWriteFailure() {
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> { });
        AtomicBoolean attemptedWrite = new AtomicBoolean();
        HttpServletResponse response = proxy(HttpServletResponse.class, (p, method, args) -> switch (method.getName()) {
            case "setContentType", "setStatus", "setHeader" -> null;
            case "getWriter" -> {
                attemptedWrite.set(true);
                throw new IOException("test write failure");
            }
            case "isCommitted" -> true;
            default -> throw new AssertionError(method.getName());
        });
        servlet.doGet(request(null), response);
        Assert.assertTrue(attemptedWrite.get());
    }

    /** Filters both view and default registry metrics while retaining content negotiation. */
    @Test
    public void servesFilteredScrapeInTheRequestedFormat() {
        Gauge other = Gauge.build("independent_metric", "test").register();
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> {
            reader.accept("sling", namedSource(), "included", counter("included", 7));
            reader.accept("sling", namedSource(), "excluded", counter("excluded", 9));
        });
        StringWriter text = new StringWriter();
        AtomicReference<String> contentType = new AtomicReference<>();
        HttpServletResponse response = proxy(HttpServletResponse.class, (p, method, args) -> switch (method.getName()) {
            case "getWriter" -> new PrintWriter(text);
            case "setContentType" -> {
                contentType.set((String) args[0]);
                yield null;
            }

            case "isCommitted" -> false;
            default -> null;
        });
        try {
            servlet.doGet(request(new String[] {"sling_included", "independent_metric"}), response);
            boolean negotiates = Arrays.stream(TextFormat.class.getMethods())
                    .anyMatch(method -> "chooseContentType".equals(method.getName()));
            Assert.assertEquals(negotiates, contentType.get().startsWith("application/openmetrics-text"));
            Assert.assertTrue(text.toString().contains("sling_included 7.0"));
            Assert.assertTrue(text.toString().contains("independent_metric 0.0"));
            Assert.assertFalse(text.toString().contains("sling_excluded"));
        } finally {
            CollectorRegistry.defaultRegistry.unregister(other);
        }
    }

    /** Filtering must not normalize an already-normalized counter family a second time. */
    @Test
    public void preservesMeterMetadataWhenFilteringAnExistingTotalSuffix() {
        PrometheusMetricsServlet servlet = new PrometheusMetricsServlet(context(), reader -> reader.accept(
                "sling", namedSource(), "requests_total",
                sink -> sink.meter("requests_total", "meter", 4, Optional.empty())));
        String sample = "sling_requests_total_total";
        for (String accept : new String[] {"text/plain", "application/openmetrics-text"}) {
            String full = scrape(servlet, accept, null);
            Assert.assertTrue(full.contains(sample + " 4.0"));
            Assert.assertEquals(full, scrape(servlet, accept, new String[] {sample}));
        }
    }

    private static String scrape(PrometheusMetricsServlet servlet, String accept, String[] names) {
        StringWriter text = new StringWriter();
        servlet.doGet(request(accept, names), proxy(HttpServletResponse.class, (p, method, args) ->
                switch (method.getName()) {
                    case "getWriter" -> new PrintWriter(text);
                    case "isCommitted" -> false;
                    default -> null;
                }));
        return text.toString();
    }

    private static MetricSource counter(String name, long count) {
        return sink -> sink.counter(name, "counter", count);
    }

    private static BundleContext context() {
        return proxy(BundleContext.class, (p, method, args) -> {
            throw new AssertionError(method.getName());
        });
    }

    private static HttpServletRequest request(String[] names) {
        return request("application/openmetrics-text", names);
    }

    private static HttpServletRequest request(String accept, String[] names) {
        return proxy(HttpServletRequest.class, (p, method, args) -> switch (method.getName()) {
            case "getParameterValues" -> names;
            case "getHeader" -> accept;
            default -> null;
        });
    }

    private static ServiceReference<?> namedSource() {
        return proxy(ServiceReference.class, (p, method, args) ->
                Constants.SERVICE_ID.equals(args[0]) ? 1L : null);
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, method, args) ->
                switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> handler.invoke(p, method, args);
                }));
    }
}

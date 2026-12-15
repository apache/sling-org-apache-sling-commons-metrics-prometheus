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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

import javax.servlet.Servlet;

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
    
    private final MetricRegistry metrics = new MetricRegistry();
    @SuppressWarnings("squid:S2226")
    private Collector exports;
    private final Logger log = LoggerFactory.getLogger(getClass());
    
    private final ConcurrentMap<MetricRegistry, CopyMetricRegistryListener> childRegistries = new ConcurrentHashMap<>();

    @Reference(
            target = "(sling.metrics.prometheus.extension=true)",
            cardinality = ReferenceCardinality.MULTIPLE,
            fieldOption = FieldOption.UPDATE,
            policy = ReferencePolicy.DYNAMIC)
    private final List<Collector> additionalCollectors = new CopyOnWriteArrayList<>();

    @Reference(service = Consumer.class, target = "(sling.metrics.prometheus.projections=true)",
            cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC)
    private volatile Consumer<Predicate<MetricFamilySamples>> projections;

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

    List<MetricFamilySamples> collectFamilies(Collector nativeExports, List<Collector> extensions) {
        List<MetricFamilySamples> nativeFamilies = nativeExports.collect();
        Consumer<Predicate<MetricFamilySamples>> projected = projections;
        if (extensions.isEmpty() && projected == null) {
            return nativeFamilies;
        }
        Map<SeriesKey, Set<String>> nativeOwners = new HashMap<>();
        for (MetricFamilySamples family : nativeFamilies) {
            for (Sample sample : family.samples) {
                nativeOwners.computeIfAbsent(new SeriesKey(sample), key -> new HashSet<>()).add(family.name);
            }
        }
        Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        Set<SeriesKey> extensionSeries = new HashSet<>();
        Predicate<MetricFamilySamples> accept = family -> {
            if (families.containsKey(family.name) || !reserveSeries(family, nativeOwners, extensionSeries)) {
                return false;
            }
            families.put(family.name, family);
            return true;
        };
        if (projected != null) {
            try {
                projected.accept(accept);
            } catch (RuntimeException | LinkageError e) {
                log.warn("Unable to collect Prometheus projections", e);
            }
        }
        for (Collector collector : extensions) {
            List<MetricFamilySamples> extensionFamilies;
            try {
                extensionFamilies = collector.collect();
            } catch (RuntimeException | LinkageError e) {
                log.warn("Unable to collect Prometheus extension {}", collector.getClass().getName(), e);
                continue;
            }
            extensionFamilies.forEach(accept::test);
        }
        nativeFamilies.forEach(family -> families.putIfAbsent(family.name, family));
        return new ArrayList<>(families.values());
    }

    private static boolean reserveSeries(
            MetricFamilySamples family, Map<SeriesKey, Set<String>> nativeOwners, Set<SeriesKey> extensionSeries) {
        Set<SeriesKey> keys = new HashSet<>();
        for (Sample sample : family.samples) {
            SeriesKey key = new SeriesKey(sample);
            Set<String> owners = nativeOwners.get(key);
            boolean ownedByOtherNativeFamily = owners != null && (owners.size() != 1 || !owners.contains(family.name));
            if (ownedByOtherNativeFamily || extensionSeries.contains(key) || !keys.add(key)) {
                return false;
            }
        }
        extensionSeries.addAll(keys);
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
        
        CopyMetricRegistryListener listener = new CopyMetricRegistryListener(this.metrics, metricRegistry, name);
        listener.start();
        childRegistries.put(metricRegistry, listener);
        log.info("Bound Metrics Registry {} ", name);
    }

    void unbindMetricRegistry(MetricRegistry metricRegistry, Map<String, Object> properties) {
        String name = registryName(metricRegistry, properties);
        
        CopyMetricRegistryListener metricRegistryListener = childRegistries.remove(metricRegistry);
        if (metricRegistryListener != null)
            metricRegistryListener.stop();
        log.info("Unbound Metrics Registry {} ", name);
    }

    private String registryName(MetricRegistry metricRegistry, Map<String, Object> properties) {
        String name = (String) properties.get("name");
        if (name == null)
            name = metricRegistry.toString();
        return name;
    }

    private static final class SeriesKey {
        private final String name;
        private final Map<String, String> labels = new HashMap<>();

        private SeriesKey(Sample sample) {
            name = sample.name;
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
    
    static class CopyMetricRegistryListener implements MetricRegistryListener {

        private MetricRegistry parent;
        private MetricRegistry child;
        private String name;

        public CopyMetricRegistryListener(MetricRegistry parent, MetricRegistry child, String name) {
            this.parent = parent;
            this.child = child;
            this.name = name;
        }
        
        public void start() {
            child.addListener(this);
        }
        
        public void stop() {
            child.removeListener(this);
            child.getMetrics().keySet().forEach(this::removeMetric);
        }

        @Override
        public void onGaugeAdded(String name, Gauge<?> gauge) {
            addMetric(name, gauge);
            
        }

        @Override
        public void onGaugeRemoved(String name) {
            removeMetric(name);
            
        }

        @Override
        public void onCounterAdded(String name, Counter counter) {
            addMetric(name, counter);
        }

        @Override
        public void onCounterRemoved(String name) {
            removeMetric(name);
        }

        @Override
        public void onHistogramAdded(String name, Histogram histogram) {
            addMetric(name, histogram);
        }

        @Override
        public void onHistogramRemoved(String name) {
            removeMetric(name);
        }

        @Override
        public void onMeterAdded(String name, Meter meter) {
            addMetric(name, meter);
        }

        @Override
        public void onMeterRemoved(String name) {
            removeMetric(name);
        }

        @Override
        public void onTimerAdded(String name, Timer timer) {
            addMetric(name, timer);
        }

        @Override
        public void onTimerRemoved(String name) {
            removeMetric(name);
        }

        private void addMetric(String metricName, Metric m) {
            parent.register(getMetricName(metricName), m);
        }

        private void removeMetric(String metricName) {
            parent.remove(getMetricName(metricName));
        }

        private String getMetricName(String metricName) {
            return name + "_" + metricName;
        }
    }
}

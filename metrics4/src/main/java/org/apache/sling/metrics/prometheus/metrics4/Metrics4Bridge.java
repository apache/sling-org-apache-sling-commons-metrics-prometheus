/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.util.Hashtable;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.codahale.metrics.MetricRegistry;
import io.prometheus.client.Collector.MetricFamilySamples;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;

/** Publishes Metrics 4 registries for both the Sling Web Console and Prometheus. */
@Component(service = Consumer.class, immediate = true, property = "sling.metrics.prometheus.projections:Boolean=true")
public final class Metrics4Bridge implements Consumer<Predicate<MetricFamilySamples>> {
    private final ServiceTracker<MetricRegistry, ServiceRegistration<MetricSource>> tracker;
    private final MetricsView view;

    /**
     * Tracks registries from this bundle's Metrics 4 class space.
     * @param context this component's bundle context
     * @param view shared reporting service that ranks adapter metrics
     */
    @Activate
    public Metrics4Bridge(BundleContext context, @Reference MetricsView view) {
        if (context == null || view == null) {
            throw new IllegalArgumentException("Bundle context and metrics view are required for Metrics 4 reporting");
        }
        this.view = view;
        tracker = new ServiceTracker<>(context, MetricRegistry.class, new RegistryServices(context));
        tracker.open();
    }

    @Deactivate
    void deactivate() {
        tracker.close();
    }

    /** {@inheritDoc} */
    @Override
    public void accept(Predicate<MetricFamilySamples> publish) {
        if (publish == null) {
            throw new IllegalArgumentException("Prometheus family predicate must not be null");
        }
        view.collect(new MetricsView.Reader() {
            @Override
            public boolean needsRates() {
                return false;
            }

            @Override
            public boolean includesNativeRegistries() {
                // The servlet already renders Metrics 3, preserving its naming and sample-collision rules.
                return false;
            }

            @Override
            public boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading) {
                PrometheusSink sink = new PrometheusSink(registry, publish);
                reading.collect(sink);
                return sink.accepted();
            }
        });
    }

    private static Hashtable<String, Object> metadata(ServiceReference<MetricRegistry> reference) {
        Hashtable<String, Object> properties = new Hashtable<>();
        Object serviceId = reference.getProperty(Constants.SERVICE_ID);
        Object name = reference.getProperty(MetricSource.NAME);
        properties.put(MetricSource.NAME,
                name instanceof String logicalName && !logicalName.isBlank() ? logicalName : "registry-" + serviceId);
        properties.put(MetricSource.ORIGINAL_SERVICE_ID, serviceId);
        properties.put(MetricSource.PRIORITY, 4);
        Object ranking = reference.getProperty(Constants.SERVICE_RANKING);
        if (ranking instanceof Integer) {
            properties.put(Constants.SERVICE_RANKING, ranking);
        }
        return properties;
    }

    private static final class RegistryServices
            implements ServiceTrackerCustomizer<MetricRegistry, ServiceRegistration<MetricSource>> {
        private final BundleContext context;

        private RegistryServices(BundleContext context) {
            this.context = context;
        }

        @Override
        public ServiceRegistration<MetricSource> addingService(ServiceReference<MetricRegistry> reference) {
            MetricRegistry registry = context.getService(reference);
            if (registry == null) {
                return null;
            }
            try {
                RegistrySource source = new RegistrySource(registry);
                Hashtable<String, Object> properties = metadata(reference);
                return context.registerService(MetricSource.class, source, properties);
            } catch (RuntimeException | LinkageError e) {
                context.ungetService(reference);
                throw e;
            }
        }

        @Override
        public void modifiedService(
                ServiceReference<MetricRegistry> reference, ServiceRegistration<MetricSource> registration) {
            Hashtable<String, Object> properties;
            do {
                properties = metadata(reference);
                registration.setProperties(properties);
                // A concurrent notification can publish newer metadata while this one is in flight.
            } while (!properties.equals(metadata(reference)));
        }

        @Override
        public void removedService(
                ServiceReference<MetricRegistry> reference, ServiceRegistration<MetricSource> registration) {
            try {
                registration.unregister();
            } finally {
                context.ungetService(reference);
            }
        }
    }

}

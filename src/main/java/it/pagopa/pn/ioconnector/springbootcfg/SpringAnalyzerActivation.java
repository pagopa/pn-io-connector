package it.pagopa.pn.ioconnector.springbootcfg;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import it.pagopa.pn.commons.utils.metrics.SpringAnalyzer;
import it.pagopa.pn.commons.utils.metrics.cloudwatch.CloudWatchMetricHandler;
import lombok.CustomLog;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.metrics.MetricsEndpoint;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Metriche CloudWatch sugli invii dei messaggi legali verso IO,
 * replicate da pn-external-registries (stessi nomi e stessa dimensione),
 * e metriche per servizio della ricezione webhook IO (chiamate ricevute, firme rifiutate ed eventi non correlati, dimensione serviceId)
 */
@Component
@CustomLog
@Import(CloudWatchMetricHandler.class)
public class SpringAnalyzerActivation extends SpringAnalyzer {

    public static final String IO_SENT_SUCCESSFULLY = "NumberOfIOMessageSentSuccessfully";
    public static final String IO_SENT_FAILURE = "NumberOfIOMessageSentFailure";

    public static final String IO_WEBHOOK_CALLS_RECEIVED = "NumberOfIOWebhookCallsReceived";
    public static final String IO_WEBHOOK_SIGNATURES_REJECTED = "NumberOfIOWebhookSignaturesRejected";
    public static final String IO_WEBHOOK_EVENTS_NOT_CORRELATED = "NumberOfIOWebhookEventsNotCorrelated";
    public static final String SERVICE_ID_DIMENSION = "serviceId";
    public static final String UNCONFIGURED_SERVICE_ID = "unconfigured";

    protected static final Collection<String> BUSINESS_METRICS = List.of(IO_SENT_SUCCESSFULLY, IO_SENT_FAILURE);

    private static final List<String> WEBHOOK_METRICS = List.of(IO_WEBHOOK_CALLS_RECEIVED, IO_WEBHOOK_SIGNATURES_REJECTED,
            IO_WEBHOOK_EVENTS_NOT_CORRELATED);

    private final MeterRegistry meterRegistry;
    private final CloudWatchMetricHandler cloudWatchMetricHandler;
    private final Map<Meter.Id, Double> confirmedWebhookValues = new ConcurrentHashMap<>();
    private final AtomicBoolean webhookSendInFlight = new AtomicBoolean(false);

    @Value("${spring.application.name}")
    private String applicationName;

    public SpringAnalyzerActivation(CloudWatchMetricHandler cloudWatchMetricHandler, MetricsEndpoint metricsEndpoint, MeterRegistry meterRegistry) {
        super(cloudWatchMetricHandler, metricsEndpoint);
        this.meterRegistry = meterRegistry;
        this.cloudWatchMetricHandler = cloudWatchMetricHandler;
        this.meterRegistry.counter(IO_SENT_SUCCESSFULLY);
        this.meterRegistry.counter(IO_SENT_FAILURE);
    }

    @Override
    public void init() {
        super.init();
        this.getMetrics().addAll(BUSINESS_METRICS);
    }

    @Override
    protected Dimension customizedDimension(Dimension dimension, String metricName) {
        if (BUSINESS_METRICS.contains(metricName)) {
            return Dimension.builder()
                    .name("events")
                    .value("courtesy-messages")
                    .build();
        }
        return super.customizedDimension(dimension, metricName);
    }

    /**
     * Dopo l'invio a CloudWatch i contatori di business vengono azzerati
     */
    @Override
    protected void metricSuccessfullSendListener(String metricName) {
        if (BUSINESS_METRICS.contains(metricName)) {
            this.meterRegistry.remove(this.meterRegistry.get(metricName).meter());
            this.meterRegistry.counter(metricName);
        } else {
            super.metricSuccessfullSendListener(metricName);
        }
    }

    public void recordWebhookCallReceived(String serviceId) {
        this.meterRegistry.counter(IO_WEBHOOK_CALLS_RECEIVED, SERVICE_ID_DIMENSION, serviceId).increment();
    }

    public void recordWebhookSignatureRejected(String serviceId) {
        this.meterRegistry.counter(IO_WEBHOOK_SIGNATURES_REJECTED, SERVICE_ID_DIMENSION, serviceId).increment();
    }

    public void recordWebhookEventNotCorrelated(String serviceId) {
        this.meterRegistry.counter(IO_WEBHOOK_EVENTS_NOT_CORRELATED, SERVICE_ID_DIMENSION, serviceId).increment();
    }

    @Override
    @Scheduled(cron = "${pn.analyzer.cloudwatch-metric-cron}")
    public void scheduledSendMetrics() {
        super.scheduledSendMetrics();
        scheduledSendWebhookMetrics();
    }

    void scheduledSendWebhookMetrics() {
        if (!webhookSendInFlight.compareAndSet(false, true)) {
            log.trace("Previous webhook metrics send still in progress, skipping");
            return;
        }
        try {
            sendWebhookMetricsDifference();
        } catch (RuntimeException e) {
            webhookSendInFlight.set(false);
            throw e;
        }
    }

    private void sendWebhookMetricsDifference() {
        String namespace = webhookNamespace();
        List<WebhookSample> samples = new ArrayList<>();
        for (String metricName : WEBHOOK_METRICS) {
            for (Counter counter : this.meterRegistry.find(metricName).counters()) {
                String serviceId = counter.getId().getTag(SERVICE_ID_DIMENSION);
                double current = counter.count();
                double difference = current - confirmedWebhookValues.getOrDefault(counter.getId(), 0.0);
                if (serviceId != null && difference > 0) {
                    MetricDatum datum = MetricDatum.builder()
                            .metricName(metricName)
                            .value(difference)
                            .dimensions(Dimension.builder().name(SERVICE_ID_DIMENSION).value(serviceId).build())
                            .build();
                    samples.add(new WebhookSample(counter.getId(), current, datum));
                }
            }
        }
        if (samples.isEmpty()) {
            log.trace("No webhook metrics to send");
            webhookSendInFlight.set(false);
            return;
        }
        List<MetricDatum> data = samples.stream().map(WebhookSample::datum).toList();
        this.cloudWatchMetricHandler.sendMetricCollection(namespace, data)
                .doFinally(signal -> webhookSendInFlight.set(false))
                .subscribe(response -> {
                            samples.forEach(sample -> confirmedWebhookValues.put(sample.id(), sample.value()));
                            log.trace("[{}] PutMetricDataResponse: {}", namespace, response);
                        },
                        throwable -> log.warn("[{}] Error sending webhook metrics", namespace, throwable));
    }

    private String webhookNamespace() {
        return "SpringAnalyzer-" + applicationName;
    }

    private record WebhookSample(Meter.Id id, double value, MetricDatum datum) {
    }
}

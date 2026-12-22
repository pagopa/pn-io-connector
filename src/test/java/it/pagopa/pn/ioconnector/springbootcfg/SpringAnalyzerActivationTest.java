package it.pagopa.pn.ioconnector.springbootcfg;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.pagopa.pn.commons.utils.metrics.SpringAnalyzer;
import it.pagopa.pn.commons.utils.metrics.cloudwatch.CloudWatchMetricHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.metrics.MetricsEndpoint;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.IO_SENT_FAILURE;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.IO_SENT_SUCCESSFULLY;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.IO_WEBHOOK_CALLS_RECEIVED;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.IO_WEBHOOK_EVENTS_NOT_CORRELATED;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.IO_WEBHOOK_SIGNATURES_REJECTED;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.SERVICE_ID_DIMENSION;
import static it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SpringAnalyzerActivationTest {

    private static final String APPLICATION_NAME = "PN-IO-CONNECTOR";

    @Mock
    private CloudWatchMetricHandler cloudWatchMetricHandler;

    @Mock
    private MetricsEndpoint metricsEndpoint;

    private MeterRegistry meterRegistry;
    private SpringAnalyzerActivation analyzer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        analyzer = new SpringAnalyzerActivation(cloudWatchMetricHandler, metricsEndpoint, meterRegistry);
        ReflectionTestUtils.setField(analyzer, "applicationName", APPLICATION_NAME);
    }

    private void givenSendReturns(Mono<PutMetricDataResponse> response) {
        when(cloudWatchMetricHandler.sendMetricCollection(anyString(), any())).thenReturn(response);
    }

    private void givenSendSucceeds() {
        givenSendReturns(Mono.just(PutMetricDataResponse.builder().build()));
    }

    private List<Collection<MetricDatum>> sentBatches(int expectedSends) {
        ArgumentCaptor<Collection<MetricDatum>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(cloudWatchMetricHandler, times(expectedSends)).sendMetricCollection(anyString(), captor.capture());
        return captor.getAllValues();
    }

    private List<MetricDatum> sentData(int expectedSends) {
        return new ArrayList<>(sentBatches(expectedSends).get(expectedSends - 1));
    }

    private MetricDatum datum(Collection<MetricDatum> data, String metricName, String serviceId) {
        List<MetricDatum> found = data.stream()
                .filter(d -> d.metricName().equals(metricName))
                .filter(d -> d.dimensions().stream()
                        .anyMatch(dim -> dim.name().equals(SERVICE_ID_DIMENSION) && dim.value().equals(serviceId)))
                .collect(Collectors.toList());
        assertThat(found).hasSize(1);
        return found.get(0);
    }

    @Test
    void metricNames_followIOSpelling() {
        assertThat(IO_WEBHOOK_CALLS_RECEIVED).isEqualTo("NumberOfIOWebhookCallsReceived");
        assertThat(IO_WEBHOOK_SIGNATURES_REJECTED).isEqualTo("NumberOfIOWebhookSignaturesRejected");
    }

    @Test
    void recordWebhookCallReceived_perService_incrementsCounterWithServiceIdTag() {
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-B");

        assertThat(meterRegistry.get(IO_WEBHOOK_CALLS_RECEIVED).tag(SERVICE_ID_DIMENSION, "SVC-A").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(IO_WEBHOOK_CALLS_RECEIVED).tag(SERVICE_ID_DIMENSION, "SVC-B").counter().count()).isEqualTo(1.0);
    }

    @Test
    void recordWebhookSignatureRejected_perService_incrementsCounterWithServiceIdTag() {
        analyzer.recordWebhookSignatureRejected("SVC-A");
        analyzer.recordWebhookSignatureRejected("SVC-A");
        analyzer.recordWebhookSignatureRejected("SVC-B");

        assertThat(meterRegistry.get(IO_WEBHOOK_SIGNATURES_REJECTED).tag(SERVICE_ID_DIMENSION, "SVC-A").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(IO_WEBHOOK_SIGNATURES_REJECTED).tag(SERVICE_ID_DIMENSION, "SVC-B").counter().count()).isEqualTo(1.0);
    }

    @Test
    void recordWebhookMetrics_receivedAndRejected_areCountedIndependently() {
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookSignatureRejected("SVC-A");

        assertThat(meterRegistry.get(IO_WEBHOOK_CALLS_RECEIVED).tag(SERVICE_ID_DIMENSION, "SVC-A").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(IO_WEBHOOK_SIGNATURES_REJECTED).tag(SERVICE_ID_DIMENSION, "SVC-A").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.find(IO_WEBHOOK_SIGNATURES_REJECTED).counters()).hasSize(1);
    }

    @Test
    void recordWebhookCallReceived_unconfiguredValue_aggregatesInSingleSeries() {
        IntStream.range(0, 50).forEach(i -> analyzer.recordWebhookCallReceived(UNCONFIGURED_SERVICE_ID));

        assertThat(meterRegistry.find(IO_WEBHOOK_CALLS_RECEIVED).counters()).hasSize(1);
        assertThat(meterRegistry.get(IO_WEBHOOK_CALLS_RECEIVED).tag(SERVICE_ID_DIMENSION, UNCONFIGURED_SERVICE_ID).counter().count()).isEqualTo(50.0);
    }

    @Test
    void recordWebhookEventNotCorrelated_perService_incrementsCounterWithServiceIdTag() {
        analyzer.recordWebhookEventNotCorrelated("SVC-A");
        analyzer.recordWebhookEventNotCorrelated("SVC-A");
        analyzer.recordWebhookEventNotCorrelated("SVC-B");

        assertThat(IO_WEBHOOK_EVENTS_NOT_CORRELATED).isEqualTo("NumberOfIOWebhookEventsNotCorrelated");
        assertThat(meterRegistry.get(IO_WEBHOOK_EVENTS_NOT_CORRELATED).tag(SERVICE_ID_DIMENSION, "SVC-A").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(IO_WEBHOOK_EVENTS_NOT_CORRELATED).tag(SERVICE_ID_DIMENSION, "SVC-B").counter().count()).isEqualTo(1.0);
    }

    @Test
    void scheduledSendWebhookMetrics_notCorrelatedCounter_sentPerServiceWithDifferenceValue() {
        givenSendSucceeds();
        meterRegistry.counter(IO_WEBHOOK_EVENTS_NOT_CORRELATED, SERVICE_ID_DIMENSION, "SVC-A").increment(3);
        meterRegistry.counter(IO_WEBHOOK_EVENTS_NOT_CORRELATED, SERVICE_ID_DIMENSION, "SVC-B").increment();
        analyzer.scheduledSendWebhookMetrics();
        meterRegistry.counter(IO_WEBHOOK_EVENTS_NOT_CORRELATED, SERVICE_ID_DIMENSION, "SVC-A").increment(2);
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(batches.get(0)).hasSize(2);
        assertThat(datum(batches.get(0), IO_WEBHOOK_EVENTS_NOT_CORRELATED, "SVC-A").value()).isEqualTo(3.0);
        assertThat(datum(batches.get(0), IO_WEBHOOK_EVENTS_NOT_CORRELATED, "SVC-B").value()).isEqualTo(1.0);
        assertThat(batches.get(1)).hasSize(1);
        assertThat(datum(batches.get(1), IO_WEBHOOK_EVENTS_NOT_CORRELATED, "SVC-A").value()).isEqualTo(2.0);
        assertThat(batches.get(0)).allSatisfy(d -> assertThat(d.dimensions()).hasSize(1));
    }

    @Test
    void scheduledSendWebhookMetrics_oneDatumPerMetricAndServicePair_withServiceIdDimensionAndValue() {
        givenSendSucceeds();
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-B");
        analyzer.recordWebhookCallReceived(UNCONFIGURED_SERVICE_ID);
        analyzer.recordWebhookSignatureRejected("SVC-A");

        analyzer.scheduledSendWebhookMetrics();

        List<MetricDatum> data = sentData(1);
        assertThat(data).hasSize(4);
        assertThat(datum(data, IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(3.0);
        assertThat(datum(data, IO_WEBHOOK_CALLS_RECEIVED, "SVC-B").value()).isEqualTo(1.0);
        assertThat(datum(data, IO_WEBHOOK_CALLS_RECEIVED, UNCONFIGURED_SERVICE_ID).value()).isEqualTo(1.0);
        assertThat(datum(data, IO_WEBHOOK_SIGNATURES_REJECTED, "SVC-A").value()).isEqualTo(1.0);
        assertThat(data).allSatisfy(d -> assertThat(d.dimensions()).hasSize(1));
    }

    @Test
    void scheduledSendWebhookMetrics_noCounters_sendsNothing() {
        analyzer.scheduledSendWebhookMetrics();

        verify(cloudWatchMetricHandler, never()).sendMetricCollection(anyString(), any());
    }

    @Test
    void scheduledSendWebhookMetrics_afterSuccessfulSend_sendsOnlyTheDifference() {
        givenSendSucceeds();
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(0), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(2.0);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(1.0);
    }

    @Test
    void scheduledSendWebhookMetrics_afterSuccessfulSendWithoutNewCalls_sendsNothing() {
        givenSendSucceeds();
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        analyzer.scheduledSendWebhookMetrics();

        verify(cloudWatchMetricHandler, times(1)).sendMetricCollection(anyString(), any());
    }

    @Test
    void scheduledSendWebhookMetrics_incrementsDuringInFlightSend_areNotLost() {
        Sinks.One<PutMetricDataResponse> response = Sinks.one();
        givenSendReturns(response.asMono());
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        response.tryEmitValue(PutMetricDataResponse.builder().build());
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(0), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(3.0);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(2.0);
    }

    @Test
    void scheduledSendWebhookMetrics_secondTickWhileSendInFlight_doesNotResend() {
        Sinks.One<PutMetricDataResponse> response = Sinks.one();
        givenSendReturns(response.asMono());
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        analyzer.scheduledSendWebhookMetrics();

        verify(cloudWatchMetricHandler, times(1)).sendMetricCollection(anyString(), any());
    }

    @Test
    void scheduledSendWebhookMetrics_afterInFlightSendCompletes_nextTickSendsAgain() {
        Sinks.One<PutMetricDataResponse> response = Sinks.one();
        givenSendReturns(response.asMono());
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();
        response.tryEmitValue(PutMetricDataResponse.builder().build());

        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(1.0);
    }

    @Test
    void scheduledSendWebhookMetrics_sendFails_differenceIsResentAtNextTick() {
        givenSendReturns(Mono.error(new IllegalStateException("cloudwatch down")));
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookSignatureRejected("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(2.0);
        assertThat(datum(batches.get(1), IO_WEBHOOK_SIGNATURES_REJECTED, "SVC-A").value()).isEqualTo(1.0);
    }

    @Test
    void scheduledSendWebhookMetrics_asyncErrorAfterIncrements_resendsFullDifference() {
        Sinks.One<PutMetricDataResponse> response = Sinks.one();
        givenSendReturns(response.asMono());
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.recordWebhookCallReceived("SVC-A");
        analyzer.scheduledSendWebhookMetrics();
        analyzer.recordWebhookCallReceived("SVC-A");
        response.tryEmitError(new IllegalStateException("cloudwatch down"));

        givenSendSucceeds();
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(3.0);
    }

    @Test
    void scheduledSendWebhookMetrics_synchronousFailureOnSend_releasesGuardAndResendsAtNextTick() {
        when(cloudWatchMetricHandler.sendMetricCollection(anyString(), any()))
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(Mono.just(PutMetricDataResponse.builder().build()));
        analyzer.recordWebhookCallReceived("SVC-A");

        assertThatThrownBy(() -> analyzer.scheduledSendWebhookMetrics()).isInstanceOf(IllegalStateException.class);
        analyzer.scheduledSendWebhookMetrics();

        List<Collection<MetricDatum>> batches = sentBatches(2);
        assertThat(datum(batches.get(1), IO_WEBHOOK_CALLS_RECEIVED, "SVC-A").value()).isEqualTo(1.0);
    }

    @Test
    void scheduledSendMetrics_sendsBusinessAndWebhookMetricsInApplicationNamespace() {
        givenSendSucceeds();
        analyzer = new SpringAnalyzerActivation(cloudWatchMetricHandler, new MetricsEndpoint(meterRegistry), meterRegistry);
        ReflectionTestUtils.setField(analyzer, "applicationName", APPLICATION_NAME);
        ReflectionTestUtils.setField(analyzer, SpringAnalyzer.class, "applicationName", APPLICATION_NAME, String.class);
        analyzer.init();
        analyzer.recordWebhookCallReceived("SVC-A");

        analyzer.scheduledSendMetrics();

        ArgumentCaptor<String> namespaces = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Collection<MetricDatum>> batches = ArgumentCaptor.forClass(Collection.class);
        verify(cloudWatchMetricHandler, times(2)).sendMetricCollection(namespaces.capture(), batches.capture());
        assertThat(namespaces.getAllValues()).containsExactly("SpringAnalyzer-PN-IO-CONNECTOR", "SpringAnalyzer-PN-IO-CONNECTOR");
        assertThat(batches.getAllValues().get(0)).extracting(MetricDatum::metricName)
                .containsExactlyInAnyOrder(IO_SENT_SUCCESSFULLY, IO_SENT_FAILURE);
        assertThat(batches.getAllValues().get(1)).extracting(MetricDatum::metricName)
                .containsExactly(IO_WEBHOOK_CALLS_RECEIVED);
    }

    @Test
    void businessMetrics_unchanged_keepFixedDimensionAndReset() {
        analyzer.init();
        meterRegistry.counter(IO_SENT_SUCCESSFULLY).increment();
        meterRegistry.counter(IO_SENT_FAILURE);

        assertThat(analyzer.customizedDimension(null, IO_SENT_SUCCESSFULLY).name()).isEqualTo("events");
        assertThat(analyzer.customizedDimension(null, IO_SENT_SUCCESSFULLY).value()).isEqualTo("courtesy-messages");

        analyzer.metricSuccessfullSendListener(IO_SENT_SUCCESSFULLY);

        assertThat(meterRegistry.get(IO_SENT_SUCCESSFULLY).counter().count()).isEqualTo(0.0);
    }

    @Test
    void scheduledSendWebhookMetrics_businessCountersNotIncluded() {
        givenSendSucceeds();
        meterRegistry.counter(IO_SENT_SUCCESSFULLY).increment();
        analyzer.recordWebhookCallReceived("SVC-A");

        analyzer.scheduledSendWebhookMetrics();

        List<MetricDatum> data = sentData(1);
        assertThat(data).extracting(MetricDatum::metricName).containsExactly(IO_WEBHOOK_CALLS_RECEIVED);
    }
}

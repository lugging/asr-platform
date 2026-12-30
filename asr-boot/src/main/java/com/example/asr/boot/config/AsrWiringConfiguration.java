package com.example.asr.boot.config;

import com.example.asr.application.port.input.RecognizeUseCase;
import com.example.asr.application.port.output.AudioDecoder;
import com.example.asr.application.scheduler.BoundedRecognitionScheduler;
import com.example.asr.application.service.AsrApplicationService;
import com.example.asr.audio.decoder.StandardAudioDecoder;
import com.example.asr.boot.lifecycle.ManagedModelLifecycle;
import com.example.asr.boot.metrics.MicrometerAsrMetricsRecorder;
import com.example.asr.boot.properties.AsrProperties;
import com.example.asr.core.model.AudioSpec;
import com.example.asr.paraformer.resource.ParaformerBundleLoader;
import com.example.asr.web.filter.RequestIdFilter;
import com.example.asr.web.mapper.AsrRequestMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AsrProperties.class)
public class AsrWiringConfiguration {

    @Bean
    public MicrometerAsrMetricsRecorder asrMetricsRecorder(MeterRegistry meterRegistry) {
        return new MicrometerAsrMetricsRecorder(meterRegistry);
    }

    @Bean
    public BoundedRecognitionScheduler boundedRecognitionScheduler(
            AsrProperties properties,
            MicrometerAsrMetricsRecorder metricsRecorder) {
        return new BoundedRecognitionScheduler(
                properties.execution().workers(),
                properties.execution().queueCapacity(),
                properties.execution().queueTimeout(),
                metricsRecorder);
    }

    @Bean
    public ParaformerBundleLoader paraformerBundleLoader() {
        return new ParaformerBundleLoader();
    }

    @Bean
    public ManagedModelLifecycle managedModelLifecycle(
            AsrProperties properties,
            ParaformerBundleLoader bundleLoader,
            BoundedRecognitionScheduler scheduler,
            MicrometerAsrMetricsRecorder metricsRecorder) {
        ManagedModelLifecycle lifecycle = new ManagedModelLifecycle(properties, bundleLoader, scheduler);
        metricsRecorder.bindRuntimeGauges(scheduler, lifecycle);
        return lifecycle;
    }

    @Bean
    public AudioDecoder audioDecoder() {
        return new StandardAudioDecoder();
    }

    @Bean
    public AudioSpec audioSpec(AsrProperties properties) {
        return new AudioSpec(
                properties.audio().sampleRate(),
                properties.audio().channels(),
                properties.audio().maxDuration(),
                properties.audio().parsedAllowedFormats());
    }

    @Bean
    public RecognizeUseCase recognizeUseCase(
            AudioDecoder audioDecoder,
            ManagedModelLifecycle managedModelLifecycle,
            BoundedRecognitionScheduler scheduler,
            AudioSpec audioSpec,
            MicrometerAsrMetricsRecorder metricsRecorder) {
        return new AsrApplicationService(
                audioDecoder,
                managedModelLifecycle,
                scheduler,
                managedModelLifecycle,
                audioSpec,
                metricsRecorder);
    }

    @Bean
    public AsrRequestMapper asrRequestMapper(AsrProperties properties) {
        return new AsrRequestMapper(
                properties.execution().requestTimeout(),
                properties.audio().maxUploadSize().toBytes());
    }

    @Bean
    public FilterRegistrationBean<RequestIdFilter> requestIdFilterRegistration() {
        FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>(new RequestIdFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/api/*");
        return registration;
    }
}

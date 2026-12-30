package com.example.asr.application.scheduler;

import com.example.asr.application.context.RecognitionContext;
import java.util.concurrent.CompletionStage;

public interface RecognitionScheduler {

    @FunctionalInterface
    interface RecognitionTask<T> {
        T execute(long queueWaitMs) throws Exception;
    }

    <T> CompletionStage<T> submit(RecognitionContext context, RecognitionTask<T> task);

    int activeTasks();

    int queuedTasks();
}

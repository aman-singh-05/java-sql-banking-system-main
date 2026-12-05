package com.banking.txn.service;

import com.banking.txn.model.TransactionRequest;
import com.banking.txn.model.TransactionResult;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class ConcurrentTransactionRunner {
    private final TransactionProcessor processor;
    private final int threads;

    public ConcurrentTransactionRunner(TransactionProcessor processor, int threads) {
        this.processor = processor;
        this.threads = Math.max(1, threads);
    }

    public List<TransactionResult> runAll(List<TransactionRequest> requests) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<CompletableFuture<TransactionResult>> futures = requests.stream()
                    .map(r -> CompletableFuture.supplyAsync(() -> processor.process(r), pool))
                    .toList();
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            return futures.stream().map(CompletableFuture::join).toList();
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(60, TimeUnit.SECONDS)) pool.shutdownNow();
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}
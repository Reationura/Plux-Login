package com.plux.login.storage;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Bounded executors for blocking work. Rejection never runs work on the caller thread.
 */
public final class AsyncDatabaseExecutor {
    private final ThreadPoolExecutor database;
    private final ThreadPoolExecutor password;
    private final ThreadPoolExecutor email;
    private final ThreadPoolExecutor http;
    private final Logger logger;
    private volatile boolean accepting = true;

    public AsyncDatabaseExecutor(int databaseThreads, int queueCapacity, int passwordThreads,
                                 int emailThreads, int httpThreads, Logger logger) {
        this.logger = logger;
        int boundedQueue = Math.max(16, Math.min(queueCapacity, 4096));
        this.database = create("PluxLogin-DB", Math.max(1, databaseThreads), boundedQueue);
        this.password = create("PluxLogin-Password", Math.max(1, passwordThreads), boundedQueue);
        this.email = create("PluxLogin-Mail", Math.max(1, emailThreads), boundedQueue);
        this.http = create("PluxLogin-HTTP", Math.max(1, httpThreads), boundedQueue);
    }

    private ThreadPoolExecutor create(String name, int threads, int queueCapacity) {
        return new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queueCapacity), new NamedThreadFactory(name),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public <T> CompletableFuture<T> database(Callable<T> task) {
        return submit(database, task, "数据库");
    }

    public <T> CompletableFuture<T> password(Callable<T> task) {
        return submit(password, task, "密码");
    }

    public <T> CompletableFuture<T> email(Callable<T> task) {
        return submit(email, task, "邮件");
    }

    public <T> CompletableFuture<T> http(Callable<T> task) {
        return submit(http, task, "HTTP");
    }

    private <T> CompletableFuture<T> submit(ThreadPoolExecutor executor, Callable<T> task, String label) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (!accepting) {
            future.completeExceptionally(new IllegalStateException("插件正在关闭"));
            return future;
        }
        try {
            executor.execute(() -> {
                if (!accepting) {
                    future.completeExceptionally(new IllegalStateException("插件正在关闭"));
                    return;
                }
                try {
                    future.complete(task.call());
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
        } catch (RuntimeException rejected) {
            logger.warning(label + "任务队列已满，已拒绝新任务");
            future.completeExceptionally(new BusyException(label + "服务繁忙，请稍后重试"));
        }
        return future;
    }

    public int getDatabaseQueueSize() { return database.getQueue().size(); }
    public int getPasswordQueueSize() { return password.getQueue().size(); }
    public int getEmailQueueSize() { return email.getQueue().size(); }
    public int getHttpQueueSize() { return http.getQueue().size(); }
    public int getDatabaseThreadCount() { return database.getCorePoolSize(); }

    public int getQueueSize() {
        return getDatabaseQueueSize() + getPasswordQueueSize() + getEmailQueueSize() + getHttpQueueSize();
    }

    public void shutdown() {
        accepting = false;
        database.shutdown();
        password.shutdown();
        email.shutdown();
        http.shutdown();
        await(database);
        await(password);
        await(email);
        await(http);
    }

    private void await(ThreadPoolExecutor executor) {
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public static final class BusyException extends RuntimeException {
        public BusyException(String message) { super(message); }
    }

    private static final class NamedThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger sequence = new AtomicInteger();

        private NamedThreadFactory(String prefix) { this.prefix = prefix; }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}

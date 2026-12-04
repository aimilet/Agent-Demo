/** 后台测试执行器：显式推进队列并模拟饱和，不使用 sleep 或把模型工作塞到主请求线程。 */
package com.fancy.taxiagent.contextmemory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

final class ContextMemoryTestExecutor extends AbstractExecutorService {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean shutdown;
    boolean reject;

    int queued() {
        return tasks.size();
    }

    void runNext() {
        tasks.removeFirst().run();
    }

    @Override
    public void execute(Runnable command) {
        if (reject || shutdown) {
            throw new RejectedExecutionException();
        }
        tasks.addLast(command);
    }

    @Override
    public void shutdown() {
        shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
        shutdown = true;
        List<Runnable> pending = new ArrayList<>(tasks);
        tasks.clear();
        return pending;
    }

    @Override
    public boolean isShutdown() {
        return shutdown;
    }

    @Override
    public boolean isTerminated() {
        return shutdown && tasks.isEmpty();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        return isTerminated();
    }
}

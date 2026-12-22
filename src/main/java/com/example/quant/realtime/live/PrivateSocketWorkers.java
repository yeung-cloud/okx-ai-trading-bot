package com.example.quant.realtime.live;

import com.example.quant.latency.ExecutionPulse;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** No caller-runs fallback: neither an order transaction nor a REST wait belongs on a socket thread. */
@Component
public final class PrivateSocketWorkers {
    private final ExecutionPulse pulse;
    private final ThreadPoolExecutor[] orders;
    private final ThreadPoolExecutor checks;

    @Autowired
    public PrivateSocketWorkers(ExecutionPulse pulse) {
        this(pulse, 4, 128);
    }

    PrivateSocketWorkers(ExecutionPulse pulse, int lanes, int capacity) {
        this.pulse = pulse;
        orders = new ThreadPoolExecutor[lanes];
        for (int i = 0; i < lanes; i++) orders[i] = pool("private-orders-" + i, 1,capacity);
        checks = pool("private-reconciliation",2,capacity);
        pulse.watch("private_orders",orders);
        pulse.watch("private_rest",checks);
    }

    private static ThreadPoolExecutor pool(String name,int threads,int capacity) {
        return new ThreadPoolExecutor(threads,threads,0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), task -> {
                    var thread = new Thread(task,"okx-" + name);
                    thread.setDaemon(true);
                    return thread;
                });
    }

    public boolean order(String owner, Runnable action) {
        return schedule(orders[Math.floorMod(owner.hashCode(),orders.length)],"private_orders",action);
    }

    public boolean reconcile(Runnable action) {
        return schedule(checks,"private_rest",action);
    }

    private boolean schedule(ThreadPoolExecutor pool,String name,Runnable action) {
        try {
            pool.execute(action);
            return true;
        } catch (RejectedExecutionException full) {
            pulse.count(name + "_rejected");
            return false;
        }
    }

    @PreDestroy
    public void close() {
        for (var pool : orders) pool.shutdownNow();
        checks.shutdownNow();
    }
}

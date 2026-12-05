package net.sculknet.sculklink;

import net.minecraft.client.Minecraft;

import java.util.concurrent.CompletableFuture;

public final class ClientThread {
    private ClientThread() {
    }

    public static void run(Runnable task) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.isSameThread()) {
            task.run();
        } else {
            mc.execute(task);
        }
    }

    public static void post(Runnable task) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            task.run();
            return;
        }
        mc.tell(task);
    }

    public static <T> void complete(CompletableFuture<T> future, T value) {
        run(() -> future.complete(value));
    }

    public static void fail(CompletableFuture<?> future, Throwable error) {
        run(() -> future.completeExceptionally(error));
    }
}

package dev.voxlumen.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.voxlumen.FrameGen;
import dev.voxlumen.Reflex;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkLatencySubmissionPresentIdNV;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Externally synchronizes RenderPearl's vkQueueSubmit2KHR with FrameGenPacer's vkQueuePresentKHR
 * and attaches NVIDIA Reflex VkLatencySubmissionPresentIdNV when active.
 */
@Mixin(VulkanQueue.Submission.class)
abstract class QueueSubmitMixin {
    @Redirect(method = "close", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"))
    private int vl$submitLocked(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence) {
        long pid = Reflex.currentSubmissionPresentId();
        if (pid > 0L && submits != null && submits.remaining() > 0 && Reflex.isDeviceSupported(queue.getDevice())) {
            int count = submits.remaining();
            int basePos = submits.position();
            try (var s = MemoryStack.stackPush()) {
                var latInfos = VkLatencySubmissionPresentIdNV.calloc(count, s);
                long[] savedNext = new long[count];
                for (int i = 0; i < count; i++) {
                    var sub = submits.get(basePos + i);
                    savedNext[i] = sub.pNext();
                    latInfos.get(i).sType$Default().pNext(savedNext[i]).presentID(pid);
                    sub.pNext(latInfos.get(i).address());
                }
                FrameGen.QUEUE_LOCK.lock();
                try {
                    return KHRSynchronization2.vkQueueSubmit2KHR(queue, submits, fence);
                } finally {
                    FrameGen.QUEUE_LOCK.unlock();
                    for (int i = 0; i < count; i++) {
                        submits.get(basePos + i).pNext(savedNext[i]);
                    }
                }
            }
        }
        FrameGen.QUEUE_LOCK.lock();
        try {
            return KHRSynchronization2.vkQueueSubmit2KHR(queue, submits, fence);
        } finally {
            FrameGen.QUEUE_LOCK.unlock();
        }
    }
}

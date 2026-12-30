package org.dromara.mica.mqtt.core.common;


import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.header.MqttFixedHeader;
import org.dromara.mica.mqtt.core.util.timer.AckTimerTask;

import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * 重试处理器，参考于 netty-mqtt-client
 *
 * @param <T> MqttMessage
 */
public final class RetryProcessor<T extends MqttMessage> {

	/**
	 * 默认重传次数上限：首次发送之后最多再重传 5 次。
	 */
	public static final int DEFAULT_PUBLISH_RETRY_COUNT = 5;
	/**
	 * 默认重传间隔（秒）。
	 */
	public static final int DEFAULT_PUBLISH_RETRY_INTERVAL_SECS = 10;

	private AckTimerTask ackTimerTask;
	private BiConsumer<MqttFixedHeader, T> handler;
	private T originalMessage;
	/**
	 * 重传次数上限，{@code <= 0} 表示不重传。
	 */
	private int maxRetryCount = DEFAULT_PUBLISH_RETRY_COUNT;
	/**
	 * 重传间隔（秒）。
	 */
	private int retryIntervalSecs = DEFAULT_PUBLISH_RETRY_INTERVAL_SECS;
	/**
	 * 重传次数耗尽后的回调，用于告警与观测，避免消息"静默"消失。
	 */
	private Runnable exhaustedHandler;

	public void start(TimerTaskService taskService) {
		Objects.requireNonNull(this.handler, "RetryProcessor handler is null.");
		this.startTimer(Objects.requireNonNull(taskService, "RetryProcessor taskService is null."));
	}

	private void startTimer(TimerTaskService taskService) {
		// 先取消上一个定时任务：同一记录在会话恢复时会在新连接上重复 start，
		// 直接覆盖会让旧任务滞留时间轮，向已关闭的连接持续重传
		this.stop();
		this.ackTimerTask = taskService.addTask((systemTimer) -> {
			return new AckTimerTask(systemTimer, () -> {
				// 复用原固定头，重传统一置 dup，是否真正生效由编码时按报文类型判定
				MqttFixedHeader fixedHeader = this.originalMessage.fixedHeader();
				fixedHeader.setDup(true);
				handler.accept(fixedHeader, originalMessage);
			}, this.maxRetryCount, this.retryIntervalSecs, this.exhaustedHandler);
		});
	}

	public void stop() {
		if (this.ackTimerTask != null) {
			this.ackTimerTask.cancel();
		}
	}

	public void setHandle(BiConsumer<MqttFixedHeader, T> runnable) {
		this.handler = runnable;
	}

	public void setOriginalMessage(T originalMessage) {
		this.originalMessage = originalMessage;
	}

	/**
	 * 设置重传策略，需在 {@link #start(TimerTaskService)} 之前调用。
	 *
	 * @param maxRetryCount    重传次数上限，{@code <= 0} 表示不重传
	 * @param retryIntervalSecs 重传间隔（秒）
	 */
	public void setRetryPolicy(int maxRetryCount, int retryIntervalSecs) {
		this.maxRetryCount = maxRetryCount;
		this.retryIntervalSecs = retryIntervalSecs;
	}

	public int getMaxRetryCount() {
		return maxRetryCount;
	}

	public int getRetryIntervalSecs() {
		return retryIntervalSecs;
	}

	/**
	 * 设置重传次数耗尽后的回调，需在 {@link #start(TimerTaskService)} 之前调用。
	 *
	 * @param exhaustedHandler 回调，可为 null
	 */
	public void setExhaustedHandler(Runnable exhaustedHandler) {
		this.exhaustedHandler = exhaustedHandler;
	}

}

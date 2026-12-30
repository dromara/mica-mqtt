package org.dromara.mica.mqtt.core.common;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * MqttPendingPublish，参考于 netty-mqtt-client
 */
public final class MqttPendingQos2Publish {
	private static final Logger logger = LoggerFactory.getLogger(MqttPendingQos2Publish.class);
	private final MqttPublishMessage incomingPublish;
	private final RetryProcessor<MqttMessage> retryProcessor = new RetryProcessor<>();

	public MqttPendingQos2Publish(MqttPublishMessage incomingPublish, MqttMessage originalMessage) {
		this.incomingPublish = incomingPublish;
		this.retryProcessor.setOriginalMessage(originalMessage);
	}

	public MqttPublishMessage getIncomingPublish() {
		return incomingPublish;
	}

	/**
	 * 设置重传策略，需在启动重传定时器之前调用。
	 *
	 * @param maxRetryCount     重传次数上限，{@code <= 0} 表示不重传
	 * @param retryIntervalSecs 重传间隔（秒）
	 */
	public void setRetryPolicy(int maxRetryCount, int retryIntervalSecs) {
		this.retryProcessor.setRetryPolicy(maxRetryCount, retryIntervalSecs);
	}

	public void startPubRecRetransmitTimer(TimerTaskService taskService, ChannelContext context) {
		this.retryProcessor.setHandle((fixedHeader, originalMessage) -> {
			boolean result = Tio.send(context, new MqttMessage(fixedHeader, originalMessage.variableHeader()));
			if (context.isServer()) {
				logger.info("retry send PubRec msg clientId:{} topic:{} result:{}",
					context.getBsId(), topic(), result);
			} else {
				logger.info("retry send PubRec msg topic:{} result:{}", topic(), result);
			}
		});
		this.retryProcessor.setExhaustedHandler(() -> {
			logger.warn("PubRec retransmission exhausted, clientId:{} topic:{} packetId:{} maxRetryCount:{}",
				context.getBsId(), topic(), packetId(), this.retryProcessor.getMaxRetryCount());
		});
		this.retryProcessor.start(taskService);
	}

	public void onPubRelReceived() {
		this.retryProcessor.stop();
	}

	/**
	 * 消息主题。
	 */
	private String topic() {
		return this.incomingPublish.variableHeader().topicName();
	}

	/**
	 * 消息包 id。
	 */
	private int packetId() {
		return this.incomingPublish.variableHeader().packetId();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		MqttPendingQos2Publish that = (MqttPendingQos2Publish) o;
		return Objects.equals(incomingPublish, that.incomingPublish);
	}

	@Override
	public int hashCode() {
		return Objects.hash(incomingPublish);
	}

}

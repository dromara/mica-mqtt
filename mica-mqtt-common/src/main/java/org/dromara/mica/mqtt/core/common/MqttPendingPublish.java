package org.dromara.mica.mqtt.core.common;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * MqttPendingPublish，参考于 netty-mqtt-client
 *
 * @author netty
 */
public final class MqttPendingPublish {
	private static final Logger logger = LoggerFactory.getLogger(MqttPendingPublish.class);
	private final MqttPublishMessage message;
	private final MqttQoS qos;
	private final RetryProcessor<MqttPublishMessage> pubRetryProcessor = new RetryProcessor<>();
	private final RetryProcessor<MqttMessage> pubRelRetryProcessor = new RetryProcessor<>();
	/**
	 * PUBREL 报文，收到 PUBREC 之后生成。
	 * <p>
	 * 非空表示已进入 QoS2 的 PUBREL 阶段：断线重连后应当补发 PUBREL 而不是 PUBLISH。
	 */
	private volatile MqttMessage pubRelMessage;

	public MqttPendingPublish(MqttPublishMessage message, MqttQoS qos) {
		this.message = message;
		this.qos = qos;
		this.pubRetryProcessor.setOriginalMessage(message);
	}

	public MqttPublishMessage getMessage() {
		return message;
	}

	public MqttQoS getQos() {
		return qos;
	}

	/**
	 * 设置重传策略，同时作用于 PUBLISH 与 PUBREL 两个重传定时器。
	 * <p>
	 * 需在启动重传定时器之前调用，否则本次重传仍使用默认策略。
	 *
	 * @param maxRetryCount     重传次数上限，<= 0 表示不重传
	 * @param retryIntervalSecs 重传间隔（秒）
	 */
	public void setRetryPolicy(int maxRetryCount, int retryIntervalSecs) {
		this.pubRetryProcessor.setRetryPolicy(maxRetryCount, retryIntervalSecs);
		this.pubRelRetryProcessor.setRetryPolicy(maxRetryCount, retryIntervalSecs);
	}

	public void startPublishRetransmissionTimer(TimerTaskService taskService, ChannelContext context) {
		this.pubRetryProcessor.setHandle(((fixedHeader, originalMessage) -> {
			MqttPublishMessage publishMessage = new MqttPublishMessage(fixedHeader, originalMessage.variableHeader(), this.message.payload());
			boolean result = Tio.send(context, publishMessage);
			if (context.isServer()) {
				logger.info("retry send Publish msg clientId:{} topic:{} qos:{} result:{}",
					context.getBsId(), topic(), qos, result);
			} else {
				logger.info("retry send Publish msg topic:{} qos:{} result:{}", topic(), qos, result);
			}
		}));
		this.pubRetryProcessor.setExhaustedHandler(() -> {
			logger.warn("Publish retransmission exhausted, clientId:{} topic:{} qos:{} packetId:{} maxRetryCount:{}",
				context.getBsId(), topic(), qos, packetId(), this.pubRetryProcessor.getMaxRetryCount());
		});
		this.pubRetryProcessor.start(taskService);
	}

	public void onPubAckReceived() {
		this.pubRetryProcessor.stop();
	}

	public void setPubRelMessage(MqttMessage pubRelMessage) {
		this.pubRelMessage = pubRelMessage;
		this.pubRelRetryProcessor.setOriginalMessage(pubRelMessage);
	}

	/**
	 * 获取 PUBREL 报文。
	 *
	 * @return PUBREL 报文，未收到 PUBREC 时为 null
	 */
	public MqttMessage getPubRelMessage() {
		return pubRelMessage;
	}

	public void startPubRelRetransmissionTimer(TimerTaskService taskService, ChannelContext context) {
		this.pubRelRetryProcessor.setHandle((fixedHeader, originalMessage) -> {
			boolean result = Tio.send(context, new MqttMessage(fixedHeader, originalMessage.variableHeader()));
			if (context.isServer()) {
				logger.info("retry send PubRel msg clientId:{} topic:{} qos:{} result:{}",
					context.getBsId(), topic(), qos, result);
			} else {
				logger.info("retry send PubRel msg topic:{} qos:{} result:{}", topic(), qos, result);
			}
		});
		this.pubRelRetryProcessor.setExhaustedHandler(() -> {
			logger.warn("PubRel retransmission exhausted, clientId:{} topic:{} qos:{} packetId:{} maxRetryCount:{}",
				context.getBsId(), topic(), qos, packetId(), this.pubRelRetryProcessor.getMaxRetryCount());
		});
		this.pubRelRetryProcessor.start(taskService);
	}

	public void onPubCompReceived() {
		this.pubRelRetryProcessor.stop();
	}

	/**
	 * 消息主题。
	 */
	private String topic() {
		return this.message.variableHeader().topicName();
	}

	/**
	 * 消息包 id。
	 */
	private int packetId() {
		return this.message.variableHeader().packetId();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		MqttPendingPublish that = (MqttPendingPublish) o;
		return Objects.equals(message, that.message) && qos == that.qos;
	}

	@Override
	public int hashCode() {
		return Objects.hash(message, qos);
	}
}

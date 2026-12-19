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
	 * 是否占用当前连接的下行额度（Receive Maximum，spec 3.1.2.11.3）。
	 * <p>
	 * 会话恢复时旧连接的在途记录要先解除占用（{@code releaseQuota}），
	 * 续发成功后再重新占用（{@code occupyQuota}），
	 * 这样"旧会话记录"与"本连接已发包"分开计数，恢复与实时投递共用同一份额度。
	 */
	private volatile boolean quotaOccupied;
	/**
	 * 是否已在当前连接上续发过。
	 * <p>
	 * 会话恢复后同一批在途记录只续发一次；续发成功后才置位，
	 * 后续由 ACK 触发的补发不会重复推送同一批记录。
	 */
	private volatile boolean resumed;
	/**
	 * 是否已经进入 PUBREL 阶段（QoS 2 的 PUBLISH 已被 PUBREC 确认）。
	 * <p>
	 * 会话恢复时按此阶段决定续发内容：未进入 PUBREL 阶段续发带 DUP 的 PUBLISH，
	 * 已进入则续发 PUBREL（spec 4.4）。
	 */
	private volatile boolean pubRelSent;
	/**
	 * 已发出的 PUBREL 报文，会话恢复时原样续发。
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
	 * 是否占用当前连接的下行额度。
	 */
	public boolean isQuotaOccupied() {
		return quotaOccupied;
	}

	/**
	 * 占用当前连接的下行额度。
	 */
	public void occupyQuota() {
		this.quotaOccupied = true;
	}

	/**
	 * 解除当前连接的下行额度占用（会话恢复时对旧连接的在途记录调用）。
	 */
	public void releaseQuota() {
		this.quotaOccupied = false;
	}

	/**
	 * 是否已在当前连接上续发过。
	 */
	public boolean isResumed() {
		return resumed;
	}

	/**
	 * 标记已在当前连接上续发。
	 */
	public void markResumed() {
		this.resumed = true;
	}

	/**
	 * 重置续发状态（会话恢复时对旧连接的在途记录调用）：
	 * 解除额度占用并允许在新连接上重新续发。
	 */
	public void resetResumeState() {
		this.quotaOccupied = false;
		this.resumed = false;
	}

	public void startPublishRetransmissionTimer(TimerTaskService taskService, ChannelContext context) {
		this.pubRetryProcessor.setHandle(((fixedHeader, originalMessage) -> {
			MqttPublishMessage publishMessage = new MqttPublishMessage(fixedHeader, originalMessage.variableHeader(), this.message.payload());
			boolean result = Tio.send(context, publishMessage);
			if (context.isServer()) {
				logger.info("retry send Publish msg clientId:{} qos:{} result:{}", context.getBsId(), qos, result);
			} else {
				logger.info("retry send Publish msg qos:{} result:{}", qos, result);
			}
		}));
		this.pubRetryProcessor.start(taskService);
	}

	public void onPubAckReceived() {
		this.pubRetryProcessor.stop();
	}

	public void setPubRelMessage(MqttMessage pubRelMessage) {
		this.pubRelMessage = pubRelMessage;
		this.pubRelSent = true;
		this.pubRelRetryProcessor.setOriginalMessage(pubRelMessage);
	}

	/**
	 * 获取已发出的 PUBREL 报文。
	 *
	 * @return PUBREL 报文，未进入 PUBREL 阶段时返回 null
	 */
	public MqttMessage getPubRelMessage() {
		return pubRelMessage;
	}

	/**
	 * 是否已经进入 PUBREL 阶段（QoS 2 的 PUBLISH 已被 PUBREC 确认）。
	 *
	 * @return 是否进入 PUBREL 阶段
	 */
	public boolean isPubRelSent() {
		return pubRelSent;
	}

	public void startPubRelRetransmissionTimer(TimerTaskService taskService, ChannelContext context) {
		this.pubRelRetryProcessor.setHandle((fixedHeader, originalMessage) -> {
			boolean result = Tio.send(context, new MqttMessage(fixedHeader, originalMessage.variableHeader()));
			if (context.isServer()) {
				logger.info("retry send PubRel msg clientId:{} qos:{} result:{}", context.getBsId(), qos, result);
			} else {
				logger.info("retry send PubRel msg qos:{} result:{}", qos, result);
			}
		});
		this.pubRelRetryProcessor.start(taskService);
	}

	public void onPubCompReceived() {
		this.pubRelRetryProcessor.stop();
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

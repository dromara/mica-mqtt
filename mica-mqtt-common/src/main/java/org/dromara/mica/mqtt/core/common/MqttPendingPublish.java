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
	 * 是否已在当前连接上发出或处理过。
	 * <p>
	 * 默认为 {@code true}：正常发布路径（服务端实时投递、保留消息下发、客户端发布）
	 * 不参与会话恢复续发，避免 ACK 触发 drain 时把在途消息误判为"旧会话记录"重复重发。
	 * 仅会话恢复时通过 {@code resetResumeState()} 清零，允许按原阶段续发一次。
	 */
	private volatile boolean resumed = true;
	/**
	 * 是否已经进入 PUBREL 阶段（QoS 2 的 PUBLISH 已被 PUBREC 确认）。
	 * <p>
	 * 会话恢复时按此阶段决定续发内容：未进入 PUBREL 阶段续发带 DUP 的 PUBLISH，
	 * 已进入则续发 PUBREL（spec 4.4）。
	 */
	private volatile boolean pubRelSent;
	/**
	 * 已发出的 PUBREL 报文，收到 PUBREC 之后生成；会话恢复时原样续发。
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
	 * @param maxRetryCount     重传次数上限，{@code <= 0} 表示不重传
	 * @param retryIntervalSecs 重传间隔（秒）
	 */
	public void setRetryPolicy(int maxRetryCount, int retryIntervalSecs) {
		this.pubRetryProcessor.setRetryPolicy(maxRetryCount, retryIntervalSecs);
		this.pubRelRetryProcessor.setRetryPolicy(maxRetryCount, retryIntervalSecs);
	}

	/**
	 * 是否占用当前连接的下行额度。
	 *
	 * @return 是否占用下行额度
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
	 *
	 * @return 是否已在当前连接上续发过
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

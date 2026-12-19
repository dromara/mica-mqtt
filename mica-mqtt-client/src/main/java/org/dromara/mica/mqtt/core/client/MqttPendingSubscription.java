package org.dromara.mica.mqtt.core.client;


import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttSubscribeMessage;
import org.dromara.mica.mqtt.core.common.RetryProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * MqttPendingSubscription，参考于 netty-mqtt-client
 */
final class MqttPendingSubscription {
	private static final Logger logger = LoggerFactory.getLogger(MqttPendingSubscription.class);
	/**
	 * 原始请求的订阅列表，保持请求顺序。
	 * <p>
	 * MQTT 5.0 的 SUBACK 会按请求顺序逐条返回原因码（spec 3.9.3），
	 * 因此这里必须保留原始列表（含已取消项），否则原因码与订阅项会错位。
	 */
	private final List<MqttClientSubscription> subscriptionList;
	/**
	 * 确认到达前被取消订阅的过滤器。
	 * <p>
	 * 取消订阅只做标记，不从原始列表中移除，避免迟到的 SUBACK 复活监听。
	 */
	private final Set<String> cancelledFilters = new HashSet<>();
	private final RetryProcessor<MqttSubscribeMessage> retryProcessor = new RetryProcessor<>();

	MqttPendingSubscription(List<MqttClientSubscription> subscriptionList, MqttSubscribeMessage message) {
		// 复制一份可写副本，避免调用方传入只读列表时后续无法处理
		this.subscriptionList = new ArrayList<>(subscriptionList);
		this.retryProcessor.setOriginalMessage(message);
	}

	/**
	 * 获取原始请求的订阅列表（保持请求顺序）。
	 *
	 * @return 订阅列表
	 */
	public List<MqttClientSubscription> getSubscriptionList() {
		return Collections.unmodifiableList(subscriptionList);
	}

	/**
	 * 获取仍然有效的订阅列表（已取消的项已剔除）。
	 *
	 * @return 订阅列表
	 */
	public List<MqttClientSubscription> getActiveSubscriptionList() {
		if (cancelledFilters.isEmpty()) {
			return Collections.unmodifiableList(subscriptionList);
		}
		List<MqttClientSubscription> activeList = new ArrayList<>(subscriptionList.size());
		for (MqttClientSubscription subscription : subscriptionList) {
			if (!cancelledFilters.contains(subscription.getTopicFilter())) {
				activeList.add(subscription);
			}
		}
		return activeList;
	}

	/**
	 * 标记取消订阅，返回是否已全部取消。
	 *
	 * @param topicFilters 取消的过滤器
	 * @return 是否已经没有待确认的订阅项
	 */
	public boolean cancel(List<String> topicFilters) {
		if (topicFilters == null || topicFilters.isEmpty()) {
			return isAllCancelled();
		}
		for (String topicFilter : topicFilters) {
			cancelledFilters.add(topicFilter);
		}
		return isAllCancelled();
	}

	/**
	 * 是否已全部取消。
	 *
	 * @return 是否已全部取消
	 */
	public boolean isAllCancelled() {
		for (MqttClientSubscription subscription : subscriptionList) {
			if (!cancelledFilters.contains(subscription.getTopicFilter())) {
				return false;
			}
		}
		return true;
	}

	/**
	 * 判断某个过滤器是否已被取消订阅。
	 *
	 * @param topicFilter 过滤器
	 * @return 是否已取消
	 */
	public boolean isCancelled(String topicFilter) {
		return cancelledFilters.contains(topicFilter);
	}

	void startRetransmitTimer(TimerTaskService taskService, ChannelContext context) {
		this.retryProcessor.setHandle((fixedHeader, originalMessage) -> {
			MqttMessage message = new MqttSubscribeMessage(fixedHeader, originalMessage.variableHeader(), originalMessage.payload());
			boolean result = Tio.send(context, message);
			logger.info("retry send Subscribe topics:{} result:{}", subscriptionList, result);
		});
		this.retryProcessor.start(taskService);
	}

	void onSubAckReceived() {
		this.retryProcessor.stop();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		MqttPendingSubscription that = (MqttPendingSubscription) o;
		return Objects.equals(subscriptionList, that.subscriptionList);
	}

	@Override
	public int hashCode() {
		return Objects.hash(subscriptionList);
	}
}

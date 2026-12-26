/*
 * Copyright (c) 2019-2029, Dreamlu 卢春梦 (596392912@qq.com & dreamlu.net).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.dromara.mica.mqtt.core.client;

import net.dreamlu.mica.net.utils.collection.IntObjectHashMap;
import net.dreamlu.mica.net.utils.collection.IntObjectMap;
import net.dreamlu.mica.net.utils.collection.MultiValueMap;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.common.MqttPendingQos2Publish;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 客户端 session 管理，包括 sub 和 pub
 *
 * @author L.cm
 */
public class DefaultMqttClientSession implements IMqttClientSession {
	private static final Logger logger = LoggerFactory.getLogger(DefaultMqttClientSession.class);
	/**
	 * packetId 递增生成器
	 */
	private final AtomicInteger packetIdGen = new AtomicInteger(1);
	/**
	 * 订阅的数据承载
	 */
	private final MultiValueMap<String, MqttClientSubscription> subscriptions = new MultiValueMap<>(new ConcurrentHashMap<>());
	private final IntObjectMap<MqttPendingSubscription> pendingSubscriptions = new IntObjectHashMap<>();
	private final IntObjectMap<MqttPendingUnSubscription> pendingUnSubscriptions = new IntObjectHashMap<>();
	private final IntObjectMap<MqttPendingPublish> pendingPublishData = new IntObjectHashMap<>();
	private final IntObjectMap<MqttPendingQos2Publish> pendingQos2PublishData = new IntObjectHashMap<>();
	/**
	 * MQTT 连接成功前的待发送发布消息队列
	 */
	private LinkedBlockingQueue<MqttPublishMessage> pendingPublishQueue;
	/**
	 * 服务端声明的上行接收上限（Receive Maximum，spec 3.1.2.11.3）。
	 * <p>
	 * 每次连接按 CONNACK 重新初始化，服务端未声明时不做上行限流。
	 */
	private volatile int receiveMaximum = IMqttClientSession.DEFAULT_RECEIVE_MAXIMUM;

	@Override
	public int getPacketId() {
		return packetIdGen.getAndUpdate(current -> (current % 0xffff) == 0 ? 1 : current + 1);
	}

	@Override
	public void addPaddingSubscribe(int messageId, MqttPendingSubscription pendingSubscription) {
		pendingSubscriptions.put(messageId, pendingSubscription);
	}

	@Override
	public MqttPendingSubscription getPaddingSubscribe(int messageId) {
		return pendingSubscriptions.get(messageId);
	}

	@Override
	public void removePaddingSubscribes(List<String> topicFilters) {
		if (topicFilters == null || topicFilters.isEmpty()) {
			return;
		}
		Set<Integer> needToRemove = new HashSet<>();
		pendingSubscriptions.forEach((messageId, pendingSubscription) -> {
			// 待确认的订阅只做取消标记，保留原始请求顺序，
			// 否则 SUBACK 的原因码会与订阅项错位（spec 3.9.3）。
			boolean allCancelled = pendingSubscription.cancel(topicFilters);
			// 如果已经被全部取消
			if (allCancelled) {
				// 停止线程
				pendingSubscription.onSubAckReceived();
				needToRemove.add(messageId);
			}
		});
		// 清除 messageId 的过程订阅
		needToRemove.forEach(pendingSubscriptions::remove);
	}

	@Override
	public MqttPendingSubscription removePaddingSubscribe(int messageId) {
		return pendingSubscriptions.remove(messageId);
	}

	@Override
	public void addSubscription(MqttClientSubscription subscription) {
		subscriptions.add(subscription.getTopicFilter(), subscription);
	}

	@Override
	public boolean isSubscribed(MqttClientSubscription clientSubscription) {
		// 1. 判断是否已经存在订阅关系
		String topicFilter = clientSubscription.getTopicFilter();
		Set<MqttClientSubscription> subscriptionSet = this.subscriptions.get(topicFilter);
		if (subscriptionSet == null || subscriptionSet.isEmpty()) {
			return false;
		}
		// 2. 存在时的逻辑
		MqttQoS mqttQoS = clientSubscription.getMqttQoS();
		IMqttClientMessageListener listener = clientSubscription.getListener();
		for (MqttClientSubscription subscription : subscriptionSet) {
			// 3. 已经存在订阅
			if (clientSubscription.equals(subscription)) {
				logger.error("MQTT Topic:{} mqttQoS:{} listener:{} duplicate subscription.", topicFilter, mqttQoS, listener);
				return true;
			}
			MqttQoS subQos = subscription.getMqttQoS();
			IMqttClientMessageListener subListener = subscription.getListener();
			// 4. 如果已经存在更高或同级别 qos
			if (subQos.value() >= mqttQoS.value()) {
				// 5. 监听器不相同则直接添加
				if (subListener != listener) {
					subscriptions.add(topicFilter, clientSubscription);
					logger.warn("MQTT Topic:{} mqttQoS:{} listener:{} has a higher level qos, added directly.", topicFilter, mqttQoS, listener);
				} else {
					logger.error("MQTT Topic:{} mqttQoS:{} listener:{} has a higher level qos, duplicate subscription.", topicFilter, mqttQoS, listener);
				}
				return true;
			}
		}
		return false;
	}

	@Override
	public List<MqttClientSubscription> getSubscriptions() {
		List<MqttClientSubscription> subscriptionList = new ArrayList<>();
		for (Set<MqttClientSubscription> mqttSubscriptions : subscriptions.values()) {
			subscriptionList.addAll(mqttSubscriptions);
		}
		return Collections.unmodifiableList(subscriptionList);
	}

	@Override
	public List<MqttClientSubscription> getMatchedSubscription(String topicName) {
		return subscriptions.values().stream()
			.flatMap(Collection::stream)
			.filter(subscription -> subscription.matches(topicName))
			.collect(Collectors.toList());
	}

	@Override
	public void removeSubscriptions(List<String> topicFilters) {
		topicFilters.forEach(subscriptions::remove);
	}

	@Override
	public void addPaddingUnSubscribe(int messageId, MqttPendingUnSubscription pendingUnSubscription) {
		pendingUnSubscriptions.put(messageId, pendingUnSubscription);
	}

	@Override
	public MqttPendingUnSubscription getPaddingUnSubscribe(int messageId) {
		return pendingUnSubscriptions.get(messageId);
	}

	@Override
	public MqttPendingUnSubscription removePaddingUnSubscribe(int messageId) {
		return pendingUnSubscriptions.remove(messageId);
	}

	@Override
	public void addPendingPublish(int messageId, MqttPendingPublish pendingPublish) {
		pendingPublishData.put(messageId, pendingPublish);
	}

	@Override
	public MqttPendingPublish getPendingPublish(int messageId) {
		return pendingPublishData.get(messageId);
	}

	@Override
	public MqttPendingPublish removePendingPublish(int messageId) {
		return pendingPublishData.remove(messageId);
	}

	@Override
	public int getPendingPublishCount() {
		return pendingPublishData.size();
	}

	@Override
	public List<MqttPendingPublish> getPendingPublishes() {
		return new ArrayList<>(pendingPublishData.values());
	}

	@Override
	public void clearPendingPublishes() {
		// 清理前先停掉重传定时器，避免任务滞留时间轮向已关闭的连接重发
		for (MqttPendingPublish pendingPublish : pendingPublishData.values()) {
			if (pendingPublish != null) {
				pendingPublish.onPubAckReceived();
				pendingPublish.onPubCompReceived();
			}
		}
		pendingPublishData.clear();
	}

	@Override
	public int getReceiveMaximum() {
		return receiveMaximum;
	}

	@Override
	public void setReceiveMaximum(int receiveMaximum) {
		this.receiveMaximum = receiveMaximum > 0 ? receiveMaximum : IMqttClientSession.DEFAULT_RECEIVE_MAXIMUM;
	}

	@Override
	public boolean hasPublishQuota() {
		return pendingPublishData.size() < receiveMaximum;
	}

	@Override
	public void addPendingQos2Publish(int messageId, MqttPendingQos2Publish pendingQos2Publish) {
		pendingQos2PublishData.put(messageId, pendingQos2Publish);
	}

	@Override
	public MqttPendingQos2Publish getPendingQos2Publish(int messageId) {
		return pendingQos2PublishData.get(messageId);
	}

	@Override
	public MqttPendingQos2Publish removePendingQos2Publish(int messageId) {
		return pendingQos2PublishData.remove(messageId);
	}

	@Override
	public boolean addPendingPublishMessage(MqttPublishMessage message) {
		if (pendingPublishQueue == null) {
			return false;
		}
		return pendingPublishQueue.offer(message);
	}

	@Override
	public List<MqttPublishMessage> getAndClearPendingPublishMessages() {
		if (pendingPublishQueue == null) {
			return Collections.emptyList();
		}
		List<MqttPublishMessage> messages = new ArrayList<>();
		pendingPublishQueue.drainTo(messages);
		return messages;
	}

	@Override
	public int getPendingPublishMessageCount() {
		return pendingPublishQueue == null ? 0 : pendingPublishQueue.size();
	}

	@Override
	public void initPendingPublishQueue(int queueSize) {
		if (queueSize > 0) {
			this.pendingPublishQueue = new LinkedBlockingQueue<>(queueSize);
		}
	}

	@Override
	public void clean() {
		subscriptions.clear();
		pendingSubscriptions.clear();
		pendingUnSubscriptions.clear();
		for (MqttPendingPublish pendingPublish : pendingPublishData.values()) {
			if (pendingPublish != null) {
				pendingPublish.onPubAckReceived();
				pendingPublish.onPubCompReceived();
			}
		}
		for (MqttPendingQos2Publish pendingQos2Publish : pendingQos2PublishData.values()) {
			if (pendingQos2Publish != null) {
				pendingQos2Publish.onPubRelReceived();
			}
		}
		pendingPublishData.clear();
		pendingQos2PublishData.clear();
		if (pendingPublishQueue != null) {
			pendingPublishQueue.clear();
		}
	}
}

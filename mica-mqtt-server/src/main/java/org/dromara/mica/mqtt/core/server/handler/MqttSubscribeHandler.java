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

package org.dromara.mica.mqtt.core.server.handler;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttCodecUtil;
import org.dromara.mica.mqtt.codec.MqttMessageType;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.codes.MqttSubAckReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.MqttSubAckMessage;
import org.dromara.mica.mqtt.codec.message.MqttSubscribeMessage;
import org.dromara.mica.mqtt.codec.message.builder.MqttSubscriptionOption;
import org.dromara.mica.mqtt.codec.message.properties.MqttSubscribeProperties;
import org.dromara.mica.mqtt.codec.message.builder.MqttSubscriptionOption.RetainedHandlingPolicy;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.common.TopicFilter;
import org.dromara.mica.mqtt.core.common.TopicFilterType;
import org.dromara.mica.mqtt.core.server.MqttServerCreator;
import org.dromara.mica.mqtt.core.server.MqttServerProperties;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerSubscribeValidator;
import org.dromara.mica.mqtt.core.server.event.IMqttSessionListener;
import org.dromara.mica.mqtt.core.server.model.Message;
import org.dromara.mica.mqtt.core.server.model.PublishBacklogEntry;
import org.dromara.mica.mqtt.core.server.model.Subscribe;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.server.store.IMqttMessageStore;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * SUBSCRIBE 消息处理器。
 *
 * @author L.cm
 */
public class MqttSubscribeHandler extends AbstractMqttMessageHandler {
	private static final Logger logger = LoggerFactory.getLogger(MqttSubscribeHandler.class);

	private final IMqttServerSubscribeValidator subscribeValidator;
	private final MqttServerProperties serverProperties;
	private final IMqttSessionManager sessionManager;
	private final IMqttSessionListener sessionListener;
	private final IMqttMessageStore messageStore;

	public MqttSubscribeHandler(MqttServerCreator serverCreator,
							ExecutorService executor,
							TimerTaskService taskService) {
		super(serverCreator, executor, taskService);
		this.subscribeValidator = serverCreator.getSubscribeValidator();
		this.serverProperties = serverCreator.getMqttServerProperties();
		this.sessionManager = serverCreator.getSessionManager();
		this.sessionListener = serverCreator.getSessionListener();
		this.messageStore = serverCreator.getMessageStore();
	}

	@Override
	public MqttMessageType[] messageTypes() {
		return new MqttMessageType[]{MqttMessageType.SUBSCRIBE};
	}

	@Override
	public void handle(ChannelContext context, MqttMessage rawMessage) {
		MqttSubscribeMessage message = (MqttSubscribeMessage) rawMessage;
		String clientId = context.getBsId();
		int packetId = message.variableHeader().messageId();
		// MQTT 5.0 Subscription Identifier：spec 3.8.4 / 3.3.2.3.5 允许在 SUBSCRIBE 一级
		// properties 中携带 varint（1 ~ 268,435,455）。该 id 关联到本次 SUBSCRIBE 的所有 topic filter。
		int subscribeSubscriptionId = extractSubscribeSubscriptionId(context, message);
		List<MqttTopicSubscription> topicSubscriptionList = message.payload().topicSubscriptions();
		List<MqttSubAckReasonCode> reasonCodeList = new ArrayList<>();
		List<String> subscribedTopicList = new ArrayList<>();
		List<Subscribe> retainSubscribeList = new ArrayList<>();
		boolean enableSubscribeValidator = subscribeValidator != null;
		boolean isMqtt5 = MqttCodecUtil.isMqtt5(context);
		for (MqttTopicSubscription subscription : topicSubscriptionList) {
			String topicFilter = subscription.topicFilter();
			try {
				TopicUtil.validateTopicFilter(topicFilter);
			} catch (IllegalArgumentException e) {
				// SUBACK reason code 数量必须与 SUBSCRIBE topic filter 数量保持一致。
				reasonCodeList.add(MqttSubAckReasonCode.TOPIC_FILTER_INVALID);
				logger.error("Subscribe - clientId:{} username:{} topicFilter:{} invalid packetId:{}", clientId, context.getUserId(), topicFilter, packetId, e);
				continue;
			}
			MqttQoS mqttQoS = subscription.qualityOfService();
			MqttSubscriptionOption option = subscription.option();
			boolean noLocal = option.isNoLocal();
			MqttSubAckReasonCode capabilityReasonCode = resolveCapabilityReasonCode(serverProperties, topicFilter,
				subscribeSubscriptionId, isMqtt5, noLocal);
			if (capabilityReasonCode != null) {
				reasonCodeList.add(capabilityReasonCode);
				logger.warn("Subscribe - clientId:{} topicFilter:{} rejected by server capability negotiation reasonCode:{} packetId:{}",
					clientId, topicFilter, capabilityReasonCode, packetId);
				continue;
			}
			if (enableSubscribeValidator && !subscribeValidator.verifyTopicFilter(context, clientId, topicFilter, mqttQoS)) {
				// 仅拒绝当前 topic filter，其他合法订阅仍继续处理并在同一个 SUBACK 中逐项返回结果。
				reasonCodeList.add(MqttSubAckReasonCode.NOT_AUTHORIZED);
				logger.error("Subscribe - clientId:{} username:{} topicFilter:{} mqttQoS:{} 没有订阅权限 packetId:{}", clientId, context.getUserId(), topicFilter, mqttQoS, packetId);
			} else {
				reasonCodeList.add(MqttSubAckReasonCode.qosGranted(mqttQoS));
				subscribedTopicList.add(topicFilter);
				boolean newSubscription = sessionManager.addSubscribe(new TopicFilter(topicFilter), clientId,
					mqttQoS.value(), noLocal, option.isRetainAsPublished(), option.retainHandling().value(),
					subscribeSubscriptionId);
				if (shouldSendRetainedMessage(option.retainHandling(), newSubscription)) {
					// 保留消息按本次订阅的 QoS 与 Subscription Identifier 补发
					retainSubscribeList.add(new Subscribe(topicFilter, clientId, mqttQoS.value(), noLocal,
						option.isRetainAsPublished(), option.retainHandling().value(), subscribeSubscriptionId));
				}
				logger.info("Subscribe - clientId:{} topicFilter:{} mqttQoS:{} noLocal:{} retainAsPublished:{} retainHandling:{} subscriptionId:{} packetId:{}",
					clientId, topicFilter, mqttQoS, noLocal, option.isRetainAsPublished(), option.retainHandling(), subscribeSubscriptionId, packetId);
				publishSubscribedEvent(context, clientId, topicFilter, mqttQoS);
			}
		}
		MqttSubAckMessage subAckMessage = MqttSubAckMessage.builder()
			.addReasonCodes(reasonCodeList.toArray(new MqttSubAckReasonCode[0]))
			.packetId(packetId)
			.build();
		boolean result = Tio.send(context, subAckMessage);
		logger.info("Subscribe - SubAck send clientId:{} subscribedTopicList:{} packetId:{} result:{}", clientId, subscribedTopicList, packetId, result);
		for (Subscribe subscribe : retainSubscribeList) {
			// 只有成功写入 session 的订阅才触发保留消息补发，失败项不能收到 retained publish。
			executor.submit(() -> sendRetainMessage(context, subscribe));
		}
	}

	static boolean shouldSendRetainedMessage(RetainedHandlingPolicy retainHandling, boolean newSubscription) {
		return RetainedHandlingPolicy.SEND_AT_SUBSCRIBE == retainHandling
			|| (RetainedHandlingPolicy.SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS == retainHandling && newSubscription);
	}

	static MqttSubAckReasonCode resolveCapabilityReasonCode(MqttServerProperties serverProperties, String topicFilter,
															int subscriptionId, boolean isMqtt5, boolean noLocal) {
		if (!isMqtt5) {
			return null;
		}
		TopicFilterType filterType = TopicFilterType.getType(topicFilter);
		// spec [MQTT-3.8.3-4]：共享订阅上设置 No Local = 1 是协议错误，拒绝该项订阅
		if (filterType != TopicFilterType.NONE && noLocal) {
			return MqttSubAckReasonCode.UNSPECIFIED_ERROR;
		}
		if (subscriptionId > 0 && !serverProperties.isSubscriptionIdentifierAvailable()) {
			return MqttSubAckReasonCode.SUBSCRIPTION_IDENTIFIERS_NOT_SUPPORTED;
		}
		TopicFilterType topicFilterType = TopicFilterType.getType(topicFilter);
		if (topicFilterType != TopicFilterType.NONE && !serverProperties.isSharedSubscriptionAvailable()) {
			return MqttSubAckReasonCode.SHARED_SUBSCRIPTIONS_NOT_SUPPORTED;
		}
		String normalizedTopicFilter;
		try {
			normalizedTopicFilter = stripSharedPrefix(topicFilter, topicFilterType);
		} catch (IllegalArgumentException e) {
			return MqttSubAckReasonCode.TOPIC_FILTER_INVALID;
		}
		if (hasWildcard(normalizedTopicFilter) && !serverProperties.isWildcardSubscriptionAvailable()) {
			return MqttSubAckReasonCode.WILDCARD_SUBSCRIPTIONS_NOT_SUPPORTED;
		}
		return null;
	}

	static boolean hasWildcard(String topicFilter) {
		return topicFilter.indexOf('+') >= 0 || topicFilter.indexOf('#') >= 0;
	}

	private static String stripSharedPrefix(String topicFilter, TopicFilterType topicFilterType) {
		if (topicFilterType == TopicFilterType.NONE) {
			return topicFilter;
		}
		return topicFilter.substring(topicFilterType.getPrefixLength(topicFilter));
	}

	/**
	 * 提取 SUBSCRIBE 报文级别的 Subscription Identifier。
	 * <p>
	 * spec 3.8.4：客户端在 SUBSCRIBE 报文 properties 中携带 varint，关联到本次所有 topic filter。
	 * spec 3.3.2.3.5：合法范围 1 ~ 268,435,455（varint 4 字节正数上限），0 由服务端视为"未设置"。
	 * 仅对 MQTT 5 客户端解析；3.x 客户端无该字段。
	 *
	 * @param context ChannelContext（用于判定 MQTT 版本）
	 * @param message SUBSCRIBE 报文
	 * @return Subscription Identifier；0 表示未设置
	 */
	private static int extractSubscribeSubscriptionId(ChannelContext context, MqttSubscribeMessage message) {
		if (!MqttCodecUtil.isMqtt5(context)) {
			return 0;
		}
		Integer subscriptionId = new MqttSubscribeProperties(message.variableHeader().properties()).getSubscriptionIdentifier();
		if (subscriptionId == null) {
			return 0;
		}
		int value = subscriptionId;
		// 防御性校验：超过 varint 上限（268,435,455）或 <= 0 时忽略，避免与 codec 层 varint 解码冲突
		if (value < 1 || value > 0x0FFFFFFF) {
			return 0;
		}
		return value;
	}

	private void sendRetainMessage(ChannelContext context, Subscribe subscribe) {
		String topic = subscribe.getTopicFilter();
		List<Message> retainMessageList = messageStore.getRetainMessage(topic);
		if (retainMessageList == null || retainMessageList.isEmpty()) {
			return;
		}
		String clientId = context.getBsId();
		int subQos = subscribe.getMqttQoS();
		for (Message retainMessage : retainMessageList) {
			// spec [MQTT-3.8.3-3]：No Local 订阅不向发布者本人补发保留消息
			if (subscribe.isNoLocal() && clientId.equals(retainMessage.getFromClientId())) {
				logger.debug("Subscribe - RetainMessage skipped due to No Local flag clientId:{} topic:{}",
					clientId, retainMessage.getTopic());
				continue;
			}
			MqttQoS publishQoS = MqttQoS.valueOf(retainMessage.getQos());
			// spec 3.3.1：实际投递 QoS 取发布 QoS 与订阅 QoS 的较小值
			MqttQoS mqttQoS = publishQoS.value() > subQos ? MqttQoS.valueOf(subQos) : publishQoS;
			// 按当前订阅与连接重建属性：剥离发布端的 Topic Alias、按已过时间扣减有效期，过期不再补发
			MqttProperties properties = rewriteRetainProperties(context, retainMessage, subscribe.getSubscriptionId());
			if (properties == null) {
				logger.debug("Subscribe - RetainMessage expired, skip clientId:{} topic:{}", clientId, retainMessage.getTopic());
				continue;
			}
			boolean isHighLevelQoS = MqttQoS.QOS1 == mqttQoS || MqttQoS.QOS2 == mqttQoS;
			int messageId = isHighLevelQoS ? sessionManager.getPacketId(clientId) : -1;
			MqttPublishMessage publishMessage = MqttPublishMessage.builder()
				.topicName(retainMessage.getTopic())
				.payload(retainMessage.getPayload())
				.qos(mqttQoS)
				.retained(true)
				.messageId(messageId)
				.properties(properties)
				.build();
			if (isHighLevelQoS) {
				MqttPendingPublish pendingPublish = new MqttPendingPublish(publishMessage, mqttQoS);
				pendingPublish.setRetryPolicy(
					serverCreator.getPublishRetryCount(), serverCreator.getPublishRetryIntervalSecs());
				if (!sessionManager.tryAddPendingPublish(clientId, messageId, pendingPublish)) {
					PublishBacklogEntry entry = new PublishBacklogEntry(
						retainMessage.getTopic(), retainMessage.getPayload(), mqttQoS,
						mqttQoS.value(), true, properties);
					if (!sessionManager.tryAddPendingPublishBacklog(clientId, entry)) {
						logger.warn("Subscribe - RetainMessage rejected, backlog full clientId:{} topic:{}", clientId, retainMessage.getTopic());
					}
					continue;
				}
				// MQTT 5 不在同一连接上按定时器重复发 PUBLISH（spec 4.4）
				if (!MqttCodecUtil.isMqtt5(context)) {
					pendingPublish.startPublishRetransmissionTimer(taskService, context);
				}
			}
			boolean result;
			try {
				result = Tio.send(context, publishMessage);
			} catch (Throwable e) {
				// 超出对端 Maximum Packet Size 等编码异常不能中断其余保留消息的下发
				logger.error("Subscribe - RetainMessage send error, rollback in-flight. clientId:{} topic:{}",
					clientId, retainMessage.getTopic(), e);
				rollbackRetainPendingPublish(clientId, isHighLevelQoS, messageId);
				continue;
			}
			if (!result) {
				rollbackRetainPendingPublish(clientId, isHighLevelQoS, messageId);
			}
			logger.debug("Subscribe - RetainMessage send clientId:{} topic:{} qos:{} messageId:{} result:{}",
				clientId, retainMessage.getTopic(), mqttQoS, messageId, result);
		}
	}

	/**
	 * 保留消息下发失败时回滚在途登记：停止重传定时器并移除记录、释放下行额度。
	 */
	private void rollbackRetainPendingPublish(String clientId, boolean isHighLevelQoS, int messageId) {
		if (!isHighLevelQoS || messageId < 0) {
			return;
		}
		MqttPendingPublish pendingPublish = sessionManager.getPendingPublish(clientId, messageId);
		sessionManager.removePendingPublish(clientId, messageId);
		if (pendingPublish != null) {
			pendingPublish.onPubAckReceived();
			pendingPublish.onPubCompReceived();
		}
	}

	/**
	 * 按当前订阅与连接重建保留消息的属性。
	 * <p>
	 * 保留消息存的是发布端快照：其中的 Topic Alias 属于发布连接，不能直接转发给订阅者；
	 * Message Expiry Interval 要按已过时间扣减。过期返回 {@code null}，不再补发。
	 */
	private MqttProperties rewriteRetainProperties(ChannelContext context, Message retainMessage, int subscriptionId) {
		MqttProperties properties = retainMessage.getProperties();
		if (mqttServer == null) {
			return MqttProperties.NO_PROPERTIES;
		}
		if (properties == null || properties.isEmpty()) {
			// 没有属性可重写（未携带属性的消息）：仍需回带本次订阅的
			// Subscription Identifier（spec 3.3.2.3.8 / MQTT-3.3.4-4），3.x 客户端原样下发
			return mqttServer.resolveSubscriptionProperties(context, MqttProperties.NO_PROPERTIES, subscriptionId);
		}
		properties = mqttServer.rewriteProperties(retainMessage.getTopic(), properties,
			retainMessage.getPublishReceivedAt(), retainMessage.getTimestamp());
		if (properties == null) {
			// 消息已过期，不再补发
			return null;
		}
		// 回带本次命中的 Subscription Identifier（spec 3.3.2.3.5）
		return mqttServer.resolveSubscriptionProperties(context, properties, subscriptionId);
	}

	private void publishSubscribedEvent(ChannelContext context, String clientId, String topicFilter, MqttQoS mqttQoS) {
		if (sessionListener == null) {
			return;
		}
		executor.execute(() -> {
			try {
				sessionListener.onSubscribed(context, clientId, topicFilter, mqttQoS);
			} catch (Throwable e) {
				logger.error("Mqtt server clientId:{} topicFilter:{} onSubscribed error.", clientId, topicFilter, e);
			}
		});
	}
}

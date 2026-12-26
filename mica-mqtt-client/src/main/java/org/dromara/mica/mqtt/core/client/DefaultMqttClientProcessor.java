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

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.hutool.CollUtil;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttMessageType;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.codes.MqttConnectReasonCode;
import org.dromara.mica.mqtt.codec.codes.MqttDisconnectReasonCode;
import org.dromara.mica.mqtt.codec.codes.MqttPubRelReasonCode;
import org.dromara.mica.mqtt.codec.message.*;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.dromara.mica.mqtt.codec.message.header.*;
import org.dromara.mica.mqtt.codec.message.payload.MqttSubAckPayload;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.common.MqttPendingQos2Publish;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;

/**
 * 默认的 mqtt 消息处理器
 *
 * @author L.cm
 */
public class DefaultMqttClientProcessor implements IMqttClientProcessor {
	private static final Logger logger = LoggerFactory.getLogger(DefaultMqttClientProcessor.class);
	private final MqttClientCreator mqttClientCreator;
	private final IMqttClientSession clientSession;
	private final IMqttClientConnectListener connectListener;
	private final IMqttClientGlobalMessageListener globalMessageListener;
	private final TimerTaskService taskService;
	private final ExecutorService executor;

	public DefaultMqttClientProcessor(MqttClientCreator mqttClientCreator) {
		this.mqttClientCreator = mqttClientCreator;
		this.clientSession = mqttClientCreator.getClientSession();
		this.connectListener = mqttClientCreator.getConnectListener();
		this.globalMessageListener = mqttClientCreator.getGlobalMessageListener();
		this.taskService = mqttClientCreator.getTaskService();
		this.executor = mqttClientCreator.getMqttExecutor();
	}

	@Override
	public void processConAck(ChannelContext context, MqttConnAckMessage message) {
		MqttConnAckVariableHeader connAckVariableHeader = message.variableHeader();
		MqttConnectReasonCode returnCode = connAckVariableHeader.connectReturnCode();
		switch (returnCode) {
			case CONNECTION_ACCEPTED:
				Integer topicAliasMaximum = message.getProperties().getTopicAliasMaximum();
				mqttClientCreator.getTopicAliasManager().reset(topicAliasMaximum == null ? 0 : topicAliasMaximum);
				Boolean subscriptionIdentifiersAvailable =
					message.getProperties().getSubscriptionIdentifiersAvailable();
				mqttClientCreator.setSubscriptionIdentifiersAvailable(
					subscriptionIdentifiersAvailable == null || subscriptionIdentifiersAvailable);
				// 0. 建立服务端声明的上行接收上限（Receive Maximum，spec 3.1.2.11.3）
				Integer receiveMaximum = message.getProperties().getReceiveMaximum();
				clientSession.setReceiveMaximum(receiveMaximum == null
					? IMqttClientSession.DEFAULT_RECEIVE_MAXIMUM : receiveMaximum);
				// 1. 连接成功的日志
				context.setAccepted(true);
				if (logger.isInfoEnabled()) {
					Node node = context.getServerNode();
					logger.info("MqttClient contextId:{} connection:{}:{} succeeded!", context.getId(), node.getIp(), node.getPort());
				}
				// 2. 发布连接通知
				publishConnectEvent(context);
				// 3. 发送订阅，不管服务端是否存在 session 都发送
				reSendSubscription(context);
				// 4. 会话恢复：服务端保留了会话则续传未完成的发布，否则结束旧交换
				if (connAckVariableHeader.isSessionPresent()) {
					resumePendingPublishes(context);
				} else {
					clientSession.clearPendingPublishes();
				}
				// 5. 发送队列中待发送的消息
				flushPendingPublishMessages(context);
				break;
			case CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD:
			case CONNECTION_REFUSED_IDENTIFIER_REJECTED:
			case CONNECTION_REFUSED_NOT_AUTHORIZED:
			case CONNECTION_REFUSED_SERVER_UNAVAILABLE:
			case CONNECTION_REFUSED_UNACCEPTABLE_PROTOCOL_VERSION:
			default:
				// 连接失败，直接断开连接，后续会重连
				String remark = "MqttClient 连接失败，原因码:" + returnCode;
				Tio.close(context, remark);
				break;
		}
	}

	/**
	 * 发布连接成功事件
	 *
	 * @param context ChannelContext
	 */
	private void publishConnectEvent(ChannelContext context) {
		// 先判断是否配置监听
		if (connectListener == null) {
			return;
		}
		// 触发客户端连接事件
		executor.submit(() -> {
			try {
				connectListener.onConnected(context, context.isReconnect());
			} catch (Throwable e) {
				logger.error(e.getMessage(), e);
			}
		});
	}

	/**
	 * 批量重新订阅
	 *
	 * @param context ChannelContext
	 */
	private void reSendSubscription(ChannelContext context) {
		// 0. 全局订阅
		Set<MqttTopicSubscription> globalSubscribe = mqttClientCreator.getGlobalSubscribe();
		if (globalSubscribe != null && !globalSubscribe.isEmpty()) {
			globalReSendSubscription(context, globalSubscribe);
		}
		List<MqttClientSubscription> reSubscriptionList = clientSession.getSubscriptions();
		// 1. 判断是否为空
		if (reSubscriptionList.isEmpty()) {
			return;
		}
		// 2. 订阅的数量
		int subscribedSize = reSubscriptionList.size();
		// 重新订阅批次大小
		int reSubscribeBatchSize = mqttClientCreator.getReSubscribeBatchSize();
		if (subscribedSize <= reSubscribeBatchSize) {
			reSendSubscription(context, reSubscriptionList);
		} else {
			List<List<MqttClientSubscription>> partitionList = CollUtil.partition(reSubscriptionList, reSubscribeBatchSize);
			for (List<MqttClientSubscription> partition : partitionList) {
				reSendSubscription(context, partition);
			}
		}
	}

	/**
	 * 全局订阅，不需要存储 session
	 *
	 * @param context                  ChannelContext
	 * @param globalReSubscriptionList globalReSubscriptionList
	 */
	private void globalReSendSubscription(ChannelContext context, Set<MqttTopicSubscription> globalReSubscriptionList) {
		int packetId = clientSession.getPacketId();
		MqttSubscribeMessage message = MqttSubscribeMessage.builder()
			.addSubscriptions(globalReSubscriptionList)
			.messageId(packetId)
			.build();
		boolean result = Tio.send(context, message);
		logger.info("MQTT globalReSubscriptionList:{} packetId:{} resubscribing result:{}", globalReSubscriptionList, packetId, result);
	}

	/**
	 * 批量重新订阅
	 *
	 * @param context            ChannelContext
	 * @param reSubscriptionList reSubscriptionList
	 */
	private void reSendSubscription(ChannelContext context, List<MqttClientSubscription> reSubscriptionList) {
		// 2. 批量重新订阅
		List<MqttTopicSubscription> topicSubscriptionList = reSubscriptionList.stream()
			.map(MqttClientSubscription::toTopicSubscription)
			.collect(Collectors.toList());
		int packetId = clientSession.getPacketId();
		MqttSubscribeMessage message = MqttSubscribeMessage.builder()
			.addSubscriptions(topicSubscriptionList)
			.messageId(packetId)
			.build();
		MqttPendingSubscription pendingSubscription = new MqttPendingSubscription(reSubscriptionList, message);
		pendingSubscription.startRetransmitTimer(taskService, context);
		clientSession.addPaddingSubscribe(packetId, pendingSubscription);
		// gitee issues #IB72L6 先添加并启动重试，再发送订阅
		boolean result = Tio.send(context, message);
		logger.info("MQTT subscriptionList:{} packetId:{} resubscribing result:{}", reSubscriptionList, packetId, result);
	}

	/**
	 * 刷新并发送队列中待发送的消息。
	 * <p>
	 * 高 QoS 消息受服务端声明的上行接收上限约束，窗口已满时剩余消息重新排队，
	 * 等 PUBACK/PUBCOMP 释放额度后再发。
	 *
	 * @param context ChannelContext
	 */
	private void flushPendingPublishMessages(ChannelContext context) {
		List<MqttPublishMessage> pendingMessages = clientSession.getAndClearPendingPublishMessages();
		if (pendingMessages.isEmpty()) {
			return;
		}
		logger.info("MQTT flushing {} pending publish messages", pendingMessages.size());
		for (MqttPublishMessage message : pendingMessages) {
			MqttQoS qos = message.fixedHeader().qosLevel();
			boolean isHighLevelQoS = MqttQoS.QOS1 == qos || MqttQoS.QOS2 == qos;
			// 如果是高版本的 qos
			if (isHighLevelQoS) {
				if (!clientSession.hasPublishQuota()) {
					// 上行窗口已满，剩余消息重新排队；队列也满时明确失败丢弃
					if (!clientSession.addPendingPublishMessage(message)) {
						logger.warn("MQTT pending publish queue full, message dropped, topic:{}",
							message.variableHeader().topicName());
					}
					continue;
				}
				MqttPendingPublish pendingPublish = new MqttPendingPublish(message, qos);
				pendingPublish.setRetryPolicy(
					mqttClientCreator.getPublishRetryCount(), mqttClientCreator.getPublishRetryIntervalSecs());
				int packetId = message.variableHeader().packetId();
				clientSession.addPendingPublish(packetId, pendingPublish);
				pendingPublish.startPublishRetransmissionTimer(taskService, context);
			}
			boolean result = Tio.send(context, message);
			if (logger.isDebugEnabled()) {
				String topicName = message.variableHeader().topicName();
				logger.debug("MQTT pending publish message sent, topic:{} result:{}", topicName, result);
			}
		}
	}

	/**
	 * 会话恢复后续传未完成的发布（spec 4.4）。
	 * <p>
	 * 按原包号、原 QoS 阶段续发：未进入 PUBREL 阶段续发带 DUP 的 PUBLISH，
	 * 已进入则续发 PUBREL。
	 *
	 * @param context ChannelContext
	 */
	private void resumePendingPublishes(ChannelContext context) {
		List<MqttPendingPublish> pendingPublishes = clientSession.getPendingPublishes();
		if (pendingPublishes.isEmpty()) {
			return;
		}
		logger.info("MQTT resuming {} pending publish messages", pendingPublishes.size());
		// 旧连接的在途记录统一复位为"待续发"：旧连接上已发出的事实随连接作废
		for (MqttPendingPublish pendingPublish : pendingPublishes) {
			pendingPublish.resetResumeState();
		}
		// 按原包号升序，保证续发顺序与原发送顺序一致
		pendingPublishes.sort(Comparator.comparingInt(p -> p.getMessage().variableHeader().packetId()));
		for (MqttPendingPublish pendingPublish : pendingPublishes) {
			if (!clientSession.hasPublishQuota()) {
				// 上行窗口已满，本次只续传能发出的部分，其余等额度释放后由 drainPendingPublishes 回补
				break;
			}
			resumeOne(context, pendingPublish);
		}
	}

	/**
	 * 续传单条在途记录并标记已续发。
	 */
	private void resumeOne(ChannelContext context, MqttPendingPublish pendingPublish) {
		MqttPublishMessage message = pendingPublish.getMessage();
		int packetId = message.variableHeader().packetId();
		if (pendingPublish.isPubRelSent()) {
			// QoS 2 已经过 PUBREC，续发 PUBREL
			MqttMessage pubRelMessage = pendingPublish.getPubRelMessage();
			if (pubRelMessage == null) {
				return;
			}
			boolean relResult = Tio.send(context, pubRelMessage);
			logger.debug("MQTT resume PubRel packetId:{} result:{}", packetId, relResult);
			pendingPublish.startPubRelRetransmissionTimer(taskService, context);
		} else {
			// 续发 PUBLISH，必须带 DUP 标识
			message.fixedHeader().setDup(true);
			boolean publishResult = Tio.send(context, message);
			logger.debug("MQTT resume Publish packetId:{} result:{}", packetId, publishResult);
			pendingPublish.startPublishRetransmissionTimer(taskService, context);
		}
		pendingPublish.markResumed();
	}

	/**
	 * ACK 释放额度后的统一排空：先回补上次因额度不足未续传的在途记录（按包号升序），
	 * 再冲刷待发队列。只冲刷队列会让额度不足时跳过的在途记录永久滞留。
	 *
	 * @param context ChannelContext
	 */
	private void drainPendingPublishes(ChannelContext context) {
		List<MqttPendingPublish> pendingPublishes = clientSession.getPendingPublishes();
		if (!pendingPublishes.isEmpty()) {
			pendingPublishes.sort(Comparator.comparingInt(p -> p.getMessage().variableHeader().packetId()));
			for (MqttPendingPublish pendingPublish : pendingPublishes) {
				if (pendingPublish.isResumed()) {
					continue;
				}
				if (!clientSession.hasPublishQuota()) {
					break;
				}
				resumeOne(context, pendingPublish);
			}
		}
		flushPendingPublishMessages(context);
	}

	@Override
	public void processSubAck(ChannelContext context, MqttSubAckMessage message) {
		int packetId = message.variableHeader().messageId();
		logger.debug("MqttClient SubAck packetId:{}", packetId);
		MqttPendingSubscription paddingSubscribe = clientSession.getPaddingSubscribe(packetId);
		if (paddingSubscribe == null) {
			return;
		}
		List<MqttClientSubscription> subscriptionList = paddingSubscribe.getSubscriptionList();
		MqttSubAckPayload subAckPayload = message.payload();
		List<Short> reasonCodeList = subAckPayload.reasonCodes();
		// reasonCodes 为空
		if (reasonCodeList.isEmpty()) {
			logger.error("MqttClient subscriptionList:{} subscribe failed reasonCodes is empty packetId:{}", subscriptionList, packetId);
			return;
		}
		int reasonCodeListSize = reasonCodeList.size();
		// 找出订阅成功的数据
		List<MqttClientSubscription> subscribedList = new ArrayList<>();
		// MQTT 3.1.1 协议未明确规定批量订阅的返回格式，批量可能只返回一个 reasonCode
		if (reasonCodeListSize == 1) {
			Short reasonCode = reasonCodeList.get(0);
			// reasonCodes 范围，0 ~ 2
			if (reasonCode != null && reasonCode >= 0 && reasonCode <= 2) {
				subscribedList.addAll(paddingSubscribe.getActiveSubscriptionList());
			}
		} else {
			// MQTT 5.0 要求 Broker 对批量订阅中的每个主题返回独立的 reason code（原因码），与订阅请求中的主题顺序一一对应
			// 防御性边界检查：报文不合规（reasonCode 少于请求主题数）时不能越界，缺失项按失败处理
			int size = Math.min(subscriptionList.size(), reasonCodeListSize);
			if (reasonCodeListSize < subscriptionList.size()) {
				logger.error("MqttClient SubAck reasonCode size:{} < requested:{}, treat missing as failure packetId:{}",
					reasonCodeListSize, subscriptionList.size(), packetId);
			}
			for (int i = 0; i < size; i++) {
				MqttClientSubscription subscription = subscriptionList.get(i);
				String topicFilter = subscription.getTopicFilter();
				Short reasonCode = reasonCodeList.get(i);
				// reasonCodes 范围
				if (reasonCode == null || reasonCode < 0 || reasonCode > 2) {
					logger.error("MqttClient topicFilter:{} subscribe failed reasonCodes:{} packetId:{}", topicFilter, reasonCode, packetId);
				} else if (paddingSubscribe.isCancelled(topicFilter)) {
					// 确认到达前已取消订阅，不复活监听
					logger.info("MqttClient topicFilter:{} unsubscribed before SubAck, skip packetId:{}", topicFilter, packetId);
				} else {
					subscribedList.add(subscription);
				}
			}
		}
		// 判断订阅结果，对于没有订阅成功的，使其触发重试
		if (subscribedList.isEmpty()) {
			if (paddingSubscribe.getActiveSubscriptionList().isEmpty()) {
				// 确认到达前已全部取消订阅，结束重试且不复活监听
				paddingSubscribe.onSubAckReceived();
				clientSession.removePaddingSubscribe(packetId);
				logger.info("MqttClient subscriptionList:{} all unsubscribed before SubAck packetId:{}", subscriptionList, packetId);
				return;
			}
			logger.error("MqttClient subscriptionList:{} subscribe failed packetId:{}", subscriptionList, packetId);
			return;
		} else {
			logger.info("MQTT subscribed:{} successfully packetId:{}", subscribedList, packetId);
		}
		paddingSubscribe.onSubAckReceived();
		clientSession.removePaddingSubscribe(packetId);
		clientSession.addSubscriptionList(subscribedList);
		// 触发已经监听的事件
		subscribedList.forEach(clientSubscription -> {
			String topicFilter = clientSubscription.getTopicFilter();
			MqttQoS mqttQoS = clientSubscription.getMqttQoS();
			IMqttClientMessageListener subscriptionListener = clientSubscription.getListener();
			executor.execute(() -> {
				try {
					subscriptionListener.onSubscribed(context, topicFilter, mqttQoS, message);
				} catch (Throwable e) {
					logger.error("MQTT topicFilter:{} subscribed onSubscribed event error.", topicFilter, e);
				}
			});
		});
	}

	@Override
	public void processPublish(ChannelContext context, MqttPublishMessage message) {
		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttPublishVariableHeader variableHeader = message.variableHeader();
		String topicName = variableHeader.topicName();
		MqttQoS mqttQoS = mqttFixedHeader.qosLevel();
		int packetId = variableHeader.packetId();
		logger.debug("MqttClient received publish topic:{} qoS:{} packetId:{}", topicName, mqttQoS, packetId);
		switch (mqttFixedHeader.qosLevel()) {
			case QOS0:
				invokeListenerForPublish(context, topicName, message);
				break;
			case QOS1:
				invokeListenerForPublish(context, topicName, message);
				if (packetId != -1) {
					MqttMessage messageAck = MqttPubAckMessage.builder()
						.packetId(packetId)
						.build();
					boolean resultPubAck = Tio.send(context, messageAck);
					logger.debug("Publish - PubAck send topicName:{} mqttQoS:{} packetId:{} result:{}", topicName, mqttQoS, packetId, resultPubAck);
				}
				break;
			case QOS2:
				if (packetId != -1) {
					MqttFixedHeader fixedHeader = new MqttFixedHeader(MqttMessageType.PUBREC, false, MqttQoS.QOS0, false, 0);
					MqttMessage pubRecMessage = new MqttMessage(fixedHeader, MqttMessageIdVariableHeader.from(packetId));
					MqttPendingQos2Publish pendingQos2Publish = new MqttPendingQos2Publish(message, pubRecMessage);
					pendingQos2Publish.setRetryPolicy(
						mqttClientCreator.getPublishRetryCount(), mqttClientCreator.getPublishRetryIntervalSecs());
					clientSession.addPendingQos2Publish(packetId, pendingQos2Publish);
					pendingQos2Publish.startPubRecRetransmitTimer(taskService, context);
					// 先启动重试再发布消息
					boolean resultPubRec = Tio.send(context, pubRecMessage);
					logger.debug("Publish - PubRec send topicName:{} mqttQoS:{} packetId:{} result:{}", topicName, mqttQoS, packetId, resultPubRec);
				}
				break;
			case FAILURE:
			default:
		}
	}

	@Override
	public void processUnSubAck(MqttUnSubAckMessage message) {
		int packetId = message.variableHeader().messageId();
		logger.debug("MqttClient UnSubAck packetId:{}", packetId);
		MqttPendingUnSubscription pendingUnSubscription = clientSession.getPaddingUnSubscribe(packetId);
		if (pendingUnSubscription == null) {
			return;
		}
		List<String> unSubscriptionTopics = pendingUnSubscription.getTopics();
		logger.info("MQTT Topic:{} successfully unSubscribed packetId:{}", unSubscriptionTopics, packetId);
		pendingUnSubscription.onUnSubAckReceived();
		clientSession.removePaddingUnSubscribe(packetId);
		clientSession.removeSubscriptions(unSubscriptionTopics);
	}

	@Override
	public void processPubAck(ChannelContext context, MqttPubAckMessage message) {
		int packetId = message.variableHeader().messageId();
		logger.debug("MqttClient PubAck packetId:{}", packetId);
		MqttPendingPublish pendingPublish = clientSession.getPendingPublish(packetId);
		if (pendingPublish == null) {
			return;
		}
		if (logger.isInfoEnabled()) {
			String topicName = pendingPublish.getMessage().variableHeader().topicName();
			logger.info("MQTT Topic:{} successfully PubAck packetId:{}", topicName, packetId);
		}
		pendingPublish.onPubAckReceived();
		clientSession.removePendingPublish(packetId);
		// 额度释放：先回补未续传的在途记录，再冲刷待发队列
		drainPendingPublishes(context);
	}

	@Override
	public void processPubRec(ChannelContext context, MqttMessage message) {
		int packetId = ((MqttMessageIdVariableHeader) message.variableHeader()).messageId();
		logger.debug("MqttClient PubRec packetId:{}", packetId);
		MqttPendingPublish pendingPublish = clientSession.getPendingPublish(packetId);
		if (pendingPublish == null) {
			return;
		}
		// PUBREC 原因码：MQTT 5.0 中 >= 0x80 表示失败（spec 3.4.2.1）
		byte reasonCode = resolvePubRecReasonCode(message);
		if (isFailureReasonCode(reasonCode)) {
			// 失败：不再进入 PUBREL 阶段，停止计时、清在途并释放额度
			pendingPublish.onPubAckReceived();
			clientSession.removePendingPublish(packetId);
			logger.error("MqttClient PubRec failed packetId:{} reasonCode:0x{}", packetId,
				String.format("%02X", reasonCode & 0xFF));
			// 额度释放：先回补未续传的在途记录，再冲刷待发队列
			drainPendingPublishes(context);
			return;
		}
		pendingPublish.onPubAckReceived();

		// 只沿用包号，构造合法的 PUBREL（PUBREC 的原因码不适用于 PUBREL）
		MqttFixedHeader fixedHeader = new MqttFixedHeader(MqttMessageType.PUBREL, false, MqttQoS.QOS1, false, 0);
		MqttMessageIdVariableHeader variableHeader = MqttMessageIdVariableHeader.from(packetId);
		MqttMessage pubRelMessage = new MqttMessage(fixedHeader, variableHeader);

		pendingPublish.setPubRelMessage(pubRelMessage);
		pendingPublish.startPubRelRetransmissionTimer(taskService, context);

		// 发送消息
		boolean result = Tio.send(context, pubRelMessage);
		logger.debug("Publish - PubRel send packetId:{} result:{}", packetId, result);
	}

	/**
	 * 提取 PUBREC 的原因码，MQTT 3.1.1 没有原因码时按成功处理。
	 *
	 * @param message MqttMessage
	 * @return 原因码
	 */
	private static byte resolvePubRecReasonCode(MqttMessage message) {
		Object variableHeader = message.variableHeader();
		if (variableHeader instanceof MqttPubReplyMessageVariableHeader) {
			return ((MqttPubReplyMessageVariableHeader) variableHeader).reasonCode();
		}
		return MqttPubRelReasonCode.SUCCESS.value();
	}

	/**
	 * 判断原因码是否表示失败（无符号比较，0x80 及以上为错误）。
	 *
	 * @param reasonCode 原因码
	 * @return 是否失败
	 */
	private static boolean isFailureReasonCode(byte reasonCode) {
		return Byte.toUnsignedInt(reasonCode) >= 0x80;
	}

	@Override
	public void processPubRel(ChannelContext context, MqttMessage message) {
		int packetId = ((MqttMessageIdVariableHeader) message.variableHeader()).messageId();
		logger.debug("MqttClient PubRel packetId:{}", packetId);
		MqttPendingQos2Publish pendingQos2Publish = clientSession.getPendingQos2Publish(packetId);
		if (pendingQos2Publish != null) {
			MqttPublishMessage incomingPublish = pendingQos2Publish.getIncomingPublish();
			String topicName = incomingPublish.variableHeader().topicName();
			this.invokeListenerForPublish(context, topicName, incomingPublish);
			pendingQos2Publish.onPubRelReceived();
			clientSession.removePendingQos2Publish(packetId);
		}
		MqttFixedHeader fixedHeader = new MqttFixedHeader(MqttMessageType.PUBCOMP, false, MqttQoS.QOS0, false, 0);
		MqttMessageIdVariableHeader variableHeader = MqttMessageIdVariableHeader.from(packetId);
		// 发送消息
		boolean result = Tio.send(context, new MqttMessage(fixedHeader, variableHeader));
		logger.debug("Publish - PubRel send packetId:{} result:{}", packetId, result);
	}

	@Override
	public void processPubComp(ChannelContext context, MqttMessage message) {
		int packetId = ((MqttMessageIdVariableHeader) message.variableHeader()).messageId();
		MqttPendingPublish pendingPublish = clientSession.getPendingPublish(packetId);
		if (pendingPublish == null) {
			return;
		}
		if (logger.isDebugEnabled()) {
			String topicName = pendingPublish.getMessage().variableHeader().topicName();
			logger.debug("MQTT Topic:{} successfully PubComp", topicName);
		}
		pendingPublish.onPubCompReceived();
		clientSession.removePendingPublish(packetId);
		// 额度释放：先回补未续传的在途记录，再冲刷待发队列
		drainPendingPublishes(context);
	}

	@Override
	public void processDisconnect(ChannelContext context, MqttMessage message) {
		// 获取端口原因
		String reasonMessage = getReason(message);
		String remark;
		if (reasonMessage != null) {
			remark = "服务端主动断开连接，原因:" + reasonMessage;
		} else {
			remark = "服务端主动断开连接";
		}
		// MQTT 5.0 规定：客户端收到服务端 DISCONNECT 后必须关闭网络连接
		Tio.close(context, remark);
	}

	/**
	 * 提取 DISCONNECT 的原因码，没有 variable header 时按正常断开（0x00）处理
	 *
	 * @param message MqttMessage
	 * @return 原因码
	 */
	private static String getReason(MqttMessage message) {
		Object variableHeader = message.variableHeader();
		if (variableHeader instanceof MqttReasonCodeAndPropertiesVariableHeader) {
			byte reasonCodeValue = ((MqttReasonCodeAndPropertiesVariableHeader) variableHeader).reasonCode();
			try {
				return MqttDisconnectReasonCode.valueOf(reasonCodeValue).toString();
			} catch (IllegalArgumentException e) {
				return e.getMessage();
			}
		} else {
			return null;
		}
	}

	/**
	 * 处理订阅的消息
	 *
	 * @param context   ChannelContext
	 * @param topicName topicName
	 * @param message   MqttPublishMessage
	 */
	private void invokeListenerForPublish(ChannelContext context, String topicName, MqttPublishMessage message) {
		final byte[] payload = message.payload();
		// 全局消息监听器
		if (globalMessageListener != null) {
			executor.submit(() -> {
				try {
					globalMessageListener.onMessage(context, topicName, message, payload);
				} catch (Throwable e) {
					logger.error(e.getMessage(), e);
				}
			});
		}
		// topic 订阅监听
		List<MqttClientSubscription> subscriptionList = clientSession.getMatchedSubscription(topicName);
		if (subscriptionList.isEmpty()) {
			if (globalMessageListener == null || mqttClientCreator.isDebug()) {
				logger.warn("Mqtt message to accept topic:{} subscriptionList is empty.", topicName);
			} else {
				logger.debug("Mqtt message to accept topic:{} subscriptionList is empty.", topicName);
			}
		} else {
			subscriptionList.forEach(subscription -> {
				IMqttClientMessageListener listener = subscription.getListener();
				executor.submit(() -> {
					try {
						listener.onMessage(context, topicName, message, payload);
					} catch (Throwable e) {
						logger.error(e.getMessage(), e);
					}
				});
			});
		}
	}

}

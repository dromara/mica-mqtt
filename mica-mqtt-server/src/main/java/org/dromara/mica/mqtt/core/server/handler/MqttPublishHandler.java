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
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.mica.IntPair;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttMessageFactory;
import org.dromara.mica.mqtt.codec.MqttMessageType;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.codes.MqttPubAckReasonCode;
import org.dromara.mica.mqtt.codec.codes.MqttPubRecReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPubAckMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.header.MqttFixedHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttMessageIdVariableHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttPubReplyMessageVariableHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttPublishVariableHeader;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.core.common.MqttPendingQos2Publish;
import org.dromara.mica.mqtt.core.server.MqttServerCreator;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerPublishPermission;
import org.dromara.mica.mqtt.core.server.pipeline.IMqttPublishPipeline;
import org.dromara.mica.mqtt.core.server.pipeline.PublishContext;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PUBLISH 消息处理器。
 *
 * @author L.cm
 */
public class MqttPublishHandler extends AbstractMqttMessageHandler {
	private static final Logger logger = LoggerFactory.getLogger(MqttPublishHandler.class);
	/**
	 * 发布串行槽位数量：同一来源的发布必须按发布顺序进入投递，
	 * 不同来源互不阻塞（按来源散列到固定数量的串行槽位）。
	 */
	private static final int PUBLISH_ORDER_STRIPES = 32;

	private final IMqttServerPublishPermission publishPermission;
	private final IMqttSessionManager sessionManager;
	private final IMqttPublishPipeline publishPipeline;
	/**
	 * 发布串行槽位：保证同一来源的相邻消息按顺序投递（spec 4.6 消息顺序）。
	 */
	private final Executor[] publishOrderExecutors;

	public MqttPublishHandler(MqttServerCreator serverCreator,
						  ExecutorService executor,
						  TimerTaskService taskService) {
		super(serverCreator, executor, taskService);
		this.publishPermission = serverCreator.getPublishPermission();
		this.sessionManager = serverCreator.getSessionManager();
		this.publishPipeline = serverCreator.getPublishPipeline();
		int stripes = Math.max(4, Math.min(PUBLISH_ORDER_STRIPES, Runtime.getRuntime().availableProcessors() * 4));
		this.publishOrderExecutors = new Executor[stripes];
		for (int i = 0; i < stripes; i++) {
			this.publishOrderExecutors[i] = new SerialExecutor(executor);
		}
	}

	@Override
	public MqttMessageType[] messageTypes() {
		return new MqttMessageType[]{MqttMessageType.PUBLISH};
	}

	@Override
	public void handle(ChannelContext context, MqttMessage rawMessage) {
		MqttPublishMessage message = (MqttPublishMessage) rawMessage;
		String clientId = context.getBsId();
		MqttFixedHeader fixedHeader = message.fixedHeader();
		MqttQoS mqttQoS = fixedHeader.qosLevel();
		MqttPublishVariableHeader variableHeader = message.variableHeader();
		String topicName = variableHeader.topicName();
		int packetId = variableHeader.packetId();
		// 1. 权限判断
		if (publishPermission != null && !publishPermission.verifyPermission(context, clientId, topicName, mqttQoS, fixedHeader.isRetain())) {
			logger.error("Mqtt clientId:{} username:{} topic:{} 没有发布权限。", clientId, context.getUserId(), topicName);
			// MQTT 5.0 下 QoS1/2 发布被拒绝也要回 ACK，避免客户端等待重传直到超时。
			sendPublishNotAuthorized(message, context, clientId, mqttQoS, topicName, packetId);
			return;
		}
		logger.debug("Publish - clientId:{} topicName:{} mqttQoS:{} packetId:{}", clientId, topicName, mqttQoS, packetId);
		switch (mqttQoS) {
			case QOS0:
				invokeListenerForPublish(context, clientId, mqttQoS, topicName, message);
				break;
			case QOS1:
				invokeListenerForPublish(context, clientId, mqttQoS, topicName, message);
				if (packetId != -1) {
					MqttMessage messageAck = MqttPubAckMessage.builder()
						.packetId(packetId)
						.reasonCode(MqttPubAckReasonCode.SUCCESS)
						.build();
					boolean resultPubAck = Tio.send(context, messageAck);
					logger.debug("Publish - PubAck send clientId:{} topicName:{} mqttQoS:{} packetId:{} result:{}", clientId, topicName, mqttQoS, packetId, resultPubAck);
				}
				break;
			case QOS2:
				if (packetId != -1) {
					MqttFixedHeader pubRecFixedHeader = new MqttFixedHeader(MqttMessageType.PUBREC, false, MqttQoS.QOS0, false, 0);
					// 使用 MQTT 5.0 可扩展 variable header；encoder 会在 3.x 连接下自动压缩成 packetId-only。
					MqttPubReplyMessageVariableHeader pubRecVariableHeader = new MqttPubReplyMessageVariableHeader(
						packetId, MqttPubRecReasonCode.SUCCESS.value(), MqttProperties.NO_PROPERTIES);
					MqttMessage pubRecMessage = new MqttMessage(pubRecFixedHeader, pubRecVariableHeader);
					MqttPendingQos2Publish pendingQos2Publish = new MqttPendingQos2Publish(message, pubRecMessage);
					pendingQos2Publish.setRetryPolicy(
						serverCreator.getPublishRetryCount(), serverCreator.getPublishRetryIntervalSecs());
					sessionManager.addPendingQos2Publish(clientId, packetId, pendingQos2Publish);
					pendingQos2Publish.startPubRecRetransmitTimer(taskService, context);
					boolean resultPubRec = Tio.send(context, pubRecMessage);
					logger.debug("Publish - PubRec send clientId:{} topicName:{} mqttQoS:{} packetId:{} result:{}", clientId, topicName, mqttQoS, packetId, resultPubRec);
				}
				break;
			case FAILURE:
			default:
				break;
		}
	}

	private void sendPublishNotAuthorized(MqttPublishMessage message, ChannelContext context, String clientId, MqttQoS mqttQoS, String topicName, int packetId) {
		if (packetId == -1) {
			return;
		}
		if (MqttQoS.QOS1 == mqttQoS) {
			MqttMessage messageAck = MqttPubAckMessage.builder()
				.packetId(packetId)
				.reasonCode(MqttPubAckReasonCode.NOT_AUTHORIZED)
				.build();
			boolean result = Tio.send(context, messageAck);
			logger.debug("Publish - PubAck rejected clientId:{} topicName:{} packetId:{} result:{}", clientId, topicName, packetId, result);
		} else if (MqttQoS.QOS2 == mqttQoS) {
			MqttFixedHeader pubRecFixedHeader = new MqttFixedHeader(MqttMessageType.PUBREC, false, MqttQoS.QOS0, false, 0);
			// QoS2 的拒绝在 PUBREC 阶段表达，客户端收到错误 reason code 后不应继续 PUBREL。
			// 被拒绝的消息不能登记到 pendingQos2Publish：登记后客户端补发 PUBREL 时，
			// MqttPubRelHandler 会按 pending 记录投递业务消息，等于绕过发布鉴权。
			// 这里只回 PUBREC，不登记在途记录；客户端若仍补发 PUBREL，
			// 服务端按 spec 4.3.3 回 PUBCOMP PACKET_IDENTIFIER_NOT_FOUND，消息不会投递。
			MqttPubReplyMessageVariableHeader pubRecVariableHeader = new MqttPubReplyMessageVariableHeader(
				packetId, MqttPubRecReasonCode.NOT_AUTHORIZED.value(), MqttProperties.NO_PROPERTIES);
			MqttMessage pubRecMessage = new MqttMessage(pubRecFixedHeader, pubRecVariableHeader);
			boolean result = Tio.send(context, pubRecMessage);
			logger.debug("Publish - PubRec rejected clientId:{} topicName:{} packetId:{} result:{}", clientId, topicName, packetId, result);
		}
	}

	private void invokeListenerForPublish(ChannelContext context, String clientId, MqttQoS mqttQoS,
										  String topicName, MqttPublishMessage publishMessage) {
		PublishContext publishContext = buildPublishContext(context, clientId, mqttQoS, topicName, publishMessage);
		if (publishContext != null) {
			// 按来源串行提交：同一发布者的相邻消息必须按顺序进入投递，
			// 否则并行执行会让订阅者收到乱序的消息。
			submitOrdered(clientId, () -> {
				try {
					publishPipeline.handle(publishContext);
				} catch (Throwable e) {
					logger.error("Mqtt server clientId:{} topic:{} publish pipeline handle error.", clientId, topicName, e);
				}
			});
		}
	}

	private PublishContext buildPublishContext(ChannelContext context, String clientId, MqttQoS mqttQoS,
											   String topicName, MqttPublishMessage publishMessage) {
		MqttFixedHeader fixedHeader = publishMessage.fixedHeader();
		MqttPublishVariableHeader variableHeader = publishMessage.variableHeader();
		Node clientNode = context.getClientNode();
		boolean isRetain = fixedHeader.isRetain();
		byte[] payload = publishMessage.payload();
		String username = context.getUserId();
		String actualTopic = topicName;
		int retainTtlSeconds = 0;
		if (isRetain) {
			IntPair<String> retainPair = TopicUtil.retainTopicName(topicName);
			int timeOut = retainPair.getKey();
			if (timeOut < 0) {
				logger.error("MqttPublishMessage topic {} 不符合 $retain/${ttl}/topic 规则.", topicName);
				return null;
			}
			actualTopic = retainPair.getValue();
			// 保留时长随上下文下发：后续再解析真实主题只会得到 0 秒
			retainTtlSeconds = timeOut;
		}
		return PublishContext.builder()
			.publishMessage(publishMessage)
			.context(context)
			.clientId(clientId)
			.username(username)
			.topic(actualTopic)
			.qos(mqttQoS)
			.dup(fixedHeader.isDup())
			.retain(isRetain)
			.payload(payload)
			.messageId(variableHeader.packetId() != -1 ? variableHeader.packetId() : null)
			.properties(variableHeader.properties())
			.peerHost(clientNode.getPeerHost())
			.nodeName(serverCreator.getNodeName())
			.timestamp(System.currentTimeMillis())
			.publishReceivedAt(System.currentTimeMillis())
			.retainTtlSeconds(retainTtlSeconds)
			.build();
	}

	/**
	 * 按发布来源把任务投递到对应的串行槽位。
	 *
	 * @param clientId 发布者 clientId
	 * @param task     发布任务
	 */
	private void submitOrdered(String clientId, Runnable task) {
		int hash = clientId == null ? 0 : clientId.hashCode() & 0x7fffffff;
		publishOrderExecutors[hash % publishOrderExecutors.length].execute(task);
	}

	/**
	 * 串行执行器：任务在共享线程池上串行执行，保证提交顺序即执行顺序。
	 */
	private static final class SerialExecutor implements Executor {
		private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
		private final Executor backend;
		private final AtomicBoolean active = new AtomicBoolean(false);

		SerialExecutor(Executor backend) {
			this.backend = backend;
		}

		@Override
		public void execute(Runnable command) {
			tasks.offer(command);
			if (active.compareAndSet(false, true)) {
				scheduleNext();
			}
		}

		private void scheduleNext() {
			backend.execute(this::runNext);
		}

		private void runNext() {
			for (;;) {
				Runnable task = tasks.poll();
				if (task == null) {
					// 队列已空：交出执行权；期间新到的任务会重新激活本执行器
					active.set(false);
					if (tasks.isEmpty() || !active.compareAndSet(false, true)) {
						return;
					}
					continue;
				}
				try {
					task.run();
				} catch (Throwable e) {
					logger.error("Mqtt server publish task execute error.", e);
				}
			}
		}
	}

	/**
	 * 暴露给 PubRelHandler 共用的发布上下文构建逻辑。
	 *
	 * @param context        ChannelContext
	 * @param publishMessage MqttPublishMessage
	 * @return PublishContext
	 */
	public PublishContext buildPublishContext(ChannelContext context, MqttPublishMessage publishMessage) {
		MqttFixedHeader fixedHeader = publishMessage.fixedHeader();
		String topicName = publishMessage.variableHeader().topicName();
		return buildPublishContext(context, context.getBsId(), fixedHeader.qosLevel(), topicName, publishMessage);
	}

	/**
	 * 暴露给 PubRelHandler 共用的发布处理逻辑。
	 *
	 * @param context        ChannelContext
	 * @param publishMessage MqttPublishMessage
	 */
	public void invokeListenerForPublish(ChannelContext context, MqttPublishMessage publishMessage) {
		MqttFixedHeader fixedHeader = publishMessage.fixedHeader();
		String topicName = publishMessage.variableHeader().topicName();
		invokeListenerForPublish(context, context.getBsId(), fixedHeader.qosLevel(), topicName, publishMessage);
	}
}

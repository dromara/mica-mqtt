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

import net.dreamlu.mica.net.client.ClientChannelContext;
import net.dreamlu.mica.net.client.TioClient;
import net.dreamlu.mica.net.client.TioClientConfig;
import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.thread.ThreadUtils;
import net.dreamlu.mica.net.utils.timer.TimerTask;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttCodecUtil;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.dromara.mica.mqtt.codec.codes.MqttDisconnectReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.MqttSubscribeMessage;
import org.dromara.mica.mqtt.codec.message.MqttUnSubscribeMessage;
import org.dromara.mica.mqtt.codec.message.builder.MqttDisconnectBuilder;
import org.dromara.mica.mqtt.codec.message.builder.MqttPublishBuilder;
import org.dromara.mica.mqtt.codec.message.builder.MqttSubscriptionOption;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.dromara.mica.mqtt.codec.message.properties.MqttDisconnectProperties;
import org.dromara.mica.mqtt.codec.properties.IntegerProperty;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.serializer.MqttSerializer;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * mqtt 客户端
 *
 * @author L.cm
 * @author ChangJin Wei (魏昌进)
 */
public final class MqttClient implements IMqttClient {
	private static final Logger logger = LoggerFactory.getLogger(MqttClient.class);
	private final TioClient tioClient;
	private final MqttClientCreator config;
	private final TioClientConfig clientTioConfig;
	private final IMqttClientSession clientSession;
	private final TimerTaskService taskService;
	private final ExecutorService mqttExecutor;
	private final MqttSerializer mqttSerializer;
	private ClientChannelContext context;
	/**
	 * 最近一次的连接上下文，断开或移除后仍然保留。
	 * <p>
	 * 无参重连时依赖它发起新连接：{@link #getContext()} 只返回仍活跃的通道，
	 * 主动断开后拿到的是 null。
	 */
	private volatile ClientChannelContext lastContext;
	/**
	 * PR10：MQTT 5.0 Topic Alias 自动维护（client 端，spec 3.3.2.3.4）。
	 * <p>可由业务方通过 {@link #setTopicAliasManager} 替换或设置 maxAlias。
	 */
	private MqttTopicAliasManager topicAliasManager;
	/**
	 * PR10：MQTT 5.0 Subscription Identifier 自动分配（client 端，spec 3.3.2.3.6）。
	 * <p>按 subscribe 调用顺序递增分配，0 表示未分配。
	 */
	private final MqttSubscriptionIdManager subscriptionIdManager = new MqttSubscriptionIdManager();

	public static MqttClientCreator create() {
		return new MqttClientCreator();
	}

	MqttClient(TioClient tioClient, MqttClientCreator config) {
		this.tioClient = tioClient;
		this.config = config;
		this.clientTioConfig = tioClient.getClientConfig();
		this.taskService = config.getTaskService();
		// 自建的默认时间轮必须显式启动：未启动时 add() 只登记任务、不入时间轮，
		// 所有重传定时器（PUBLISH/PUBREL/SUBSCRIBE 等）都会静默失效
		if (config.isTaskServiceOwned()) {
			this.taskService.start();
		}
		this.mqttExecutor = config.getMqttExecutor();
		this.clientSession = config.getClientSession();
		this.mqttSerializer = config.getMqttSerializer();
		this.topicAliasManager = config.getTopicAliasManager();
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param listener    MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subQos0(String topicFilter, IMqttClientMessageListener listener) {
		return subscribe(topicFilter, MqttQoS.QOS0, listener);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param listener    MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subQos1(String topicFilter, IMqttClientMessageListener listener) {
		return subscribe(topicFilter, MqttQoS.QOS1, listener);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param listener    MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subQos2(String topicFilter, IMqttClientMessageListener listener) {
		return subscribe(topicFilter, MqttQoS.QOS2, listener);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param mqttQoS     MqttQoS
	 * @param listener    MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subscribe(String topicFilter, MqttQoS mqttQoS, IMqttClientMessageListener listener) {
		return subscribe(topicFilter, mqttQoS, listener, null);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param option      MqttSubscriptionOption
	 * @param listener    MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subscribe(String topicFilter, MqttSubscriptionOption option, IMqttClientMessageListener listener) {
		return subscribe(topicFilter, option, listener, null);
	}

	/**
	 * 订阅
	 *
	 * @param mqttQoS     MqttQoS
	 * @param topicFilter topicFilter
	 * @param listener    MqttMessageListener
	 * @param properties  MqttProperties
	 * @return MqttClient
	 */
	public MqttClient subscribe(String topicFilter, MqttQoS mqttQoS, IMqttClientMessageListener listener, MqttProperties properties) {
		return subscribe(topicFilter, MqttSubscriptionOption.from(mqttQoS), listener, properties);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilter topicFilter
	 * @param option      MqttSubscriptionOption
	 * @param listener    MqttMessageListener
	 * @param properties  MqttProperties
	 * @return MqttClient
	 */
	public MqttClient subscribe(String topicFilter, MqttSubscriptionOption option, IMqttClientMessageListener listener, MqttProperties properties) {
		return subscribe(Collections.singletonList(new MqttClientSubscription(topicFilter, option, listener)), properties);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilters topicFilter 数组
	 * @param mqttQoS      MqttQoS
	 * @param listener     MqttMessageListener
	 * @return MqttClient
	 */
	public MqttClient subscribe(String[] topicFilters, MqttQoS mqttQoS, IMqttClientMessageListener listener) {
		return subscribe(topicFilters, mqttQoS, listener, null);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilters topicFilter 数组
	 * @param mqttQoS      MqttQoS
	 * @param listener     MqttMessageListener
	 * @param properties   MqttProperties
	 * @return MqttClient
	 */
	public MqttClient subscribe(String[] topicFilters, MqttQoS mqttQoS, IMqttClientMessageListener listener, MqttProperties properties) {
		return subscribe(topicFilters, MqttSubscriptionOption.from(mqttQoS), listener, properties);
	}

	/**
	 * 订阅
	 *
	 * @param topicFilters topicFilter 数组
	 * @param option       MqttSubscriptionOption
	 * @param listener     MqttMessageListener
	 * @param properties   MqttProperties
	 * @return MqttClient
	 */
	public MqttClient subscribe(String[] topicFilters, MqttSubscriptionOption option, IMqttClientMessageListener listener, MqttProperties properties) {
		Objects.requireNonNull(topicFilters, "MQTT subscribe topicFilters is null.");
		List<MqttClientSubscription> subscriptionList = new ArrayList<>();
		for (String topicFilter : topicFilters) {
			subscriptionList.add(new MqttClientSubscription(topicFilter, option, listener));
		}
		return subscribe(subscriptionList, properties);
	}

	/**
	 * 批量订阅
	 *
	 * @param subscriptionList 订阅集合
	 * @return MqttClient
	 */
	public MqttClient subscribe(List<MqttClientSubscription> subscriptionList) {
		return subscribe(subscriptionList, null);
	}

	/**
	 * 批量订阅
	 *
	 * @param subscriptionList 订阅集合
	 * @param properties       MqttProperties
	 * @return MqttClient
	 */
	public MqttClient subscribe(List<MqttClientSubscription> subscriptionList, MqttProperties properties) {
		// 1. 先判断是否已经订阅过，重复订阅，直接跳出
		List<MqttClientSubscription> needSubscriptionList = new ArrayList<>();
		for (MqttClientSubscription subscription : subscriptionList) {
			// 校验 topicFilter
			TopicUtil.validateTopicFilter(subscription.getTopicFilter());
			boolean subscribed = clientSession.isSubscribed(subscription);
			if (!subscribed) {
				needSubscriptionList.add(subscription);
			}
		}
		// 2. 已经订阅的跳出
		if (needSubscriptionList.isEmpty()) {
			return this;
		}
		List<MqttTopicSubscription> topicSubscriptionList = needSubscriptionList.stream()
			.map(MqttClientSubscription::toTopicSubscription)
			.collect(Collectors.toList());
		// 3. 没有订阅过
		int messageId = clientSession.getPacketId();
		// PR10：MQTT 5 Subscription Identifier 自动分配（spec 3.3.2.3.6）
		MqttProperties subscribeProperties = applySubscriptionIdentifier(properties);
		MqttSubscribeMessage message = MqttSubscribeMessage.builder()
			.addSubscriptions(topicSubscriptionList)
			.messageId(messageId)
			.properties(subscribeProperties)
			.build();
		// 4. 已经连接成功，直接订阅逻辑，未连接成功的添加到订阅列表，连接成功时会重连。
		ClientChannelContext clientContext = getContext();
		if (clientContext != null && clientContext.isAccepted()) {
			MqttPendingSubscription pendingSubscription = new MqttPendingSubscription(needSubscriptionList, message);
			pendingSubscription.startRetransmitTimer(taskService, clientContext);
			clientSession.addPaddingSubscribe(messageId, pendingSubscription);
			// gitee issues #IB72L6 先添加并启动重试，再发送订阅
			boolean result = Tio.send(clientContext, message);
			logger.info("MQTT subscriptionList:{} messageId:{} subscribing result:{}", needSubscriptionList, messageId, result);
		} else {
			clientSession.addSubscriptionList(needSubscriptionList);
		}
		return this;
	}

	/**
	 * 取消订阅
	 *
	 * @param topicFilters topicFilter 集合
	 * @return MqttClient
	 */
	public MqttClient unSubscribe(String... topicFilters) {
		return unSubscribe(Arrays.asList(topicFilters));
	}

	/**
	 * 取消订阅
	 *
	 * @param topicFilters topicFilter 集合
	 * @return MqttClient
	 */
	public MqttClient unSubscribe(List<String> topicFilters) {
		// 1. 校验 topicFilter
		TopicUtil.validateTopicFilter(topicFilters);
		// 2. 优先取消本地订阅
		clientSession.removePaddingSubscribes(topicFilters);
		clientSession.removeSubscriptions(topicFilters);
		// 3. 发送取消订阅到服务端
		int messageId = clientSession.getPacketId();
		MqttUnSubscribeMessage message = MqttUnSubscribeMessage.builder()
			.addTopicFilters(topicFilters)
			.messageId(messageId)
			.build();
		MqttPendingUnSubscription pendingUnSubscription = new MqttPendingUnSubscription(topicFilters, message);
		ClientChannelContext clientContext = getContext();
		// 4. 启动取消订阅线程
		// mqtt 尚未连接成功时无需发送，本地订阅已经移除，重连后不会再订阅该 topic
		if (clientContext != null && clientContext.isAccepted()) {
			clientSession.addPaddingUnSubscribe(messageId, pendingUnSubscription);
			pendingUnSubscription.startRetransmissionTimer(taskService, clientContext);
			// 5. 发送取消订阅的消息
			boolean result = Tio.send(clientContext, message);
			logger.info("MQTT Topic:{} messageId:{} unSubscribing result:{}", topicFilters, messageId, result);
		}
		return this;
	}

	/**
	 * 发布消息
	 *
	 * @param topic   topic
	 * @param payload 消息内容
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload) {
		return publish(topic, payload, MqttQoS.QOS0);
	}

	/**
	 * 发布消息
	 *
	 * @param topic   topic
	 * @param payload 消息内容
	 * @param qos     MqttQoS
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload, MqttQoS qos) {
		return publish(topic, payload, qos, false);
	}

	/**
	 * 发布消息
	 *
	 * @param topic   topic
	 * @param payload 消息内容
	 * @param retain  是否在服务器上保留消息
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload, boolean retain) {
		return publish(topic, payload, MqttQoS.QOS0, retain);
	}

	/**
	 * 发布消息
	 *
	 * @param topic   topic
	 * @param payload 消息体
	 * @param qos     MqttQoS
	 * @param retain  是否在服务器上保留消息
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload, MqttQoS qos, boolean retain) {
		return publish(topic, payload, qos, (publishBuilder) -> publishBuilder.retained(retain));
	}

	/**
	 * 发布消息
	 *
	 * @param topic      topic
	 * @param payload    消息体
	 * @param qos        MqttQoS
	 * @param retain     是否在服务器上保留消息
	 * @param properties MqttProperties
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload, MqttQoS qos, boolean retain, MqttProperties properties) {
		return publish(topic, payload, qos, (publishBuilder) -> publishBuilder.retained(retain).properties(properties));
	}

	/**
	 * 发布消息
	 *
	 * @param topic   topic
	 * @param payload 消息体
	 * @param qos     MqttQoS
	 * @param builder PublishBuilder
	 * @return 是否发送成功
	 */
	public boolean publish(String topic, Object payload, MqttQoS qos, Consumer<MqttPublishBuilder> builder) {
		MqttPublishBuilder publishBuilder = MqttPublishMessage.builder();
		// 序列化
		byte[] newPayload = payload instanceof byte[] ? (byte[]) payload : mqttSerializer.serialize(payload);
		// 自定义配置
		builder.accept(publishBuilder);
		// 内置配置
		publishBuilder.topicName(topic)
			.payload(newPayload)
			.qos(qos);
		return publish(publishBuilder);
	}

	/**
	 * 发布消息
	 *
	 * @param builder PublishBuilder
	 * @return 是否发送成功
	 */
	public boolean publish(MqttPublishBuilder builder) {
		String topic = Objects.requireNonNull(builder.getTopicName(), "topic is null");
		// 校验 topic
		TopicUtil.validateTopicName(topic);
		MqttQoS qos = Objects.requireNonNull(builder.getQos(), "qos is null");
		// qos 判断
		boolean isHighLevelQoS = MqttQoS.QOS1 == qos || MqttQoS.QOS2 == qos;
		int messageId = isHighLevelQoS ? clientSession.getPacketId() : -1;
		ClientChannelContext clientContext = getContext();
		// mqtt 尚未连接成功的情况，加入待发送队列
		// https://gitee.com/dromara/mica-mqtt/issues/IC4DWT
		if (clientContext == null || !clientContext.isAccepted()) {
			// Topic Alias 只在当前网络连接内有效。离线消息必须保留完整 topic，
			// 不能把基于旧连接映射的空 topic 消息放入待发送队列。
			MqttPublishMessage message = builder
				.messageId(messageId)
				.build();
			// 只有开启待发送队列功能时才添加消息到队列
			if (config.isPendingPublishQueueEnabled()) {
				boolean queued = clientSession.addPendingPublishMessage(message);
				int queueSize = clientSession.getPendingPublishMessageCount();
				if (queueSize > 0) {
					logger.warn("MQTT 尚未连接成功, 消息添加到待发布队列, 队列大小:{}", queueSize);
				}
				return queued;
			} else {
				logger.warn("MQTT 尚未连接成功, 待发送消息队列未开启, 消息被丢弃, topic:{}", topic);
				return false;
			}
		}
		// 服务端声明的上行接收上限已满（spec 3.1.2.11.3），排队等待额度释放。
		// 排队消息不应用 Topic Alias：Topic Alias 只在当前网络连接内有效，
		// 队列消息可能在下一次连接上才发出。
		if (isHighLevelQoS && !clientSession.hasPublishQuota()) {
			if (config.isPendingPublishQueueEnabled()) {
				MqttPublishMessage queuedMessage = builder
					.messageId(messageId)
					.build();
				boolean queued = clientSession.addPendingPublishMessage(queuedMessage);
				logger.warn("MQTT 上行窗口已满, 消息进入待发布队列, topic:{}", topic);
				return queued;
			}
			logger.warn("MQTT 上行窗口已满, 待发送消息队列未开启, 消息被丢弃, topic:{}", topic);
			return false;
		}
		// MQTT 5 Topic Alias 只能在 CONNACK 成功后按服务端宣告的上限应用。
		// QoS1/2 报文会进入在途表并在重连后按原报文续发，而 Topic Alias 只在当前连接内
		// 有效——续发携带新连接未映射的空 topic 会被服务端拒绝，因此只对 QoS0 应用。
		if (!isHighLevelQoS) {
			applyTopicAlias(builder);
		}
		MqttPublishMessage message = builder
			.messageId(messageId)
			.build();
		// 如果是高版本的 qos
		if (isHighLevelQoS) {
			MqttPendingPublish pendingPublish = new MqttPendingPublish(message, qos);
			pendingPublish.setRetryPolicy(
				config.getPublishRetryCount(), config.getPublishRetryIntervalSecs());
			clientSession.addPendingPublish(messageId, pendingPublish);
			pendingPublish.startPublishRetransmissionTimer(taskService, clientContext);
		}
		// 发送消息
		boolean result = Tio.send(clientContext, message);
		logger.debug("MQTT Topic:{} qos:{} retain:{} publish result:{}", topic, qos, builder.isRetained(), result);
		return result;
	}

	/**
	 * 添加定时任务，注意：如果抛出异常，会终止后续任务，请自行处理异常
	 *
	 * @param command runnable
	 * @param delay   delay
	 * @return TimerTask
	 */
	public TimerTask schedule(Runnable command, long delay) {
		return this.tioClient.schedule(command, delay);
	}

	/**
	 * 添加定时任务，注意：如果抛出异常，会终止后续任务，请自行处理异常
	 *
	 * @param command  runnable
	 * @param delay    delay
	 * @param executor 用于自定义线程池，处理耗时业务
	 * @return TimerTask
	 */
	public TimerTask schedule(Runnable command, long delay, Executor executor) {
		return this.tioClient.schedule(command, delay, executor);
	}

	/**
	 * 添加定时任务
	 *
	 * @param command runnable
	 * @param delay   delay
	 * @return TimerTask
	 */
	public TimerTask scheduleOnce(Runnable command, long delay) {
		return this.tioClient.scheduleOnce(command, delay);
	}

	/**
	 * 添加定时任务
	 *
	 * @param command  runnable
	 * @param delay    delay
	 * @param executor 用于自定义线程池，处理耗时业务
	 * @return TimerTask
	 */
	public TimerTask scheduleOnce(Runnable command, long delay, Executor executor) {
		return this.tioClient.scheduleOnce(command, delay, executor);
	}

	/**
	 * 异步连接
	 *
	 * @return TioClient
	 */
	MqttClient start(boolean sync) {
		// PR10：每次新连接（重连）都需要重置 Topic Alias / Subscription Identifier 状态，
		// spec 3.3.2.3.4 规定重连后 alias 映射必须重新建立。
		this.topicAliasManager.clear();
		this.subscriptionIdManager.reset();
		// 启动 tio
		Node node = new Node(config.getIp(), config.getPort());
		try {
			if (sync) {
				this.tioClient.connect(node, config.getBindIp(), config.getBindPort(), config.getTimeout());
			} else {
				this.tioClient.asyncConnect(node, config.getBindIp(), config.getBindPort(), config.getTimeout());
			}
			return this;
		} catch (Exception e) {
			throw new IllegalStateException("Mica mqtt client async start fail.", e);
		}
	}

	/**
	 * 重连
	 * <p>
	 * 旧连接已结束时不能依赖 {@link #getContext()}（只返回仍活跃的通道），
	 * 否则主动断开后调用重连不会有任何新连接。这里复用最近一次的连接上下文，
	 * 与自动重连走同一个目标，避免并发拨号。
	 */
	public void reconnect() {
		ClientChannelContext channelContext = getContext();
		if (channelContext == null) {
			channelContext = this.lastContext;
		}
		if (channelContext != null) {
			try {
				// 判断是否 removed
				if (channelContext.isRemoved()) {
					channelContext.setRemoved(false);
				}
				tioClient.reconnect(channelContext, config.getTimeout());
			} catch (Exception e) {
				logger.error("mqtt client reconnect error", e);
			}
			return;
		}
		// 从未建立过连接，按保存的目标直接拨号
		try {
			tioClient.connect(new Node(config.getIp(), config.getPort()),
				config.getBindIp(), config.getBindPort(), config.getTimeout());
		} catch (Exception e) {
			logger.error("mqtt client reconnect error", e);
		}
	}

	/**
	 * 重连到新的服务端节点
	 *
	 * @param ip   ip
	 * @param port port
	 * @return 是否成功
	 */
	public boolean reconnect(String ip, int port) {
		return reconnect(new Node(ip, port));
	}

	/**
	 * 重连到新的服务端节点
	 *
	 * @param serverNode Node
	 * @return 是否成功
	 */
	public boolean reconnect(Node serverNode) {
		// 更新 ip 和端口
		this.config.ip(serverNode.getIp()).port(serverNode.getPort());
		// 获取老的，老的有可能为 null，因为已经关闭，进入 closes 里：https://gitee.com/dromara/mica-mqtt/issues/IBY5LQ
		ClientChannelContext oldContext = getContext();
		if (oldContext == null) {
			// 如果是已经关闭的连接，设置 serverNode，下一次重连触发就会使用新的 serverNode
			Set<ChannelContext> closedSet = clientTioConfig.closeds;
			if (closedSet != null && !closedSet.isEmpty()) {
				ChannelContext closedContext = closedSet.iterator().next();
				closedContext.setServerNode(serverNode);
			}
		} else {
			// 切换 serverNode，关闭连接，触发重连任务去连接新的 serverNode
			oldContext.setServerNode(serverNode);
			Tio.close(oldContext, "切换服务地址：" + serverNode);
		}
		return false;
	}

	/**
	 * 断开 mqtt 连接
	 *
	 * @return 是否成功
	 */
	public boolean disconnect() {
		ClientChannelContext channelContext = getContext();
		if (channelContext == null) {
			return false;
		}
		boolean result = Tio.bSend(channelContext, MqttMessage.DISCONNECT);
		if (result) {
			Tio.close(channelContext, null, "MqttClient disconnect.", true);
		}
		return result;
	}

	/**
	 * 断开 mqtt 连接，支持 MQTT 5.0 Reason Code 和 Properties。
	 *
	 * @param reasonCode 断开原因码
	 * @param properties MQTT 5.0 DISCONNECT properties
	 * @return 是否成功
	 */
	public boolean disconnect(MqttDisconnectReasonCode reasonCode, MqttDisconnectProperties properties) {
		ClientChannelContext channelContext = getContext();
		if (channelContext == null) {
			return false;
		}
		// 对外暴露消息专用 properties 类型，避免调用方直接拼装通用 MqttProperties。
		MqttMessage disconnectMessage = new MqttDisconnectBuilder()
			.reasonCode(reasonCode)
			.properties(properties == null ? MqttProperties.NO_PROPERTIES : properties.getProperties())
			.build();
		boolean result = Tio.bSend(channelContext, disconnectMessage);
		if (result) {
			Tio.close(channelContext, null, "MqttClient disconnect.", true);
		}
		return result;
	}

	/**
	 * 停止客户端
	 *
	 * @return 是否停止成功
	 */
	public boolean stop() {
		// 1. 断开连接
		if (config.isDisconnectBeforeStop()) {
			this.disconnect();
		}
		// 2. 停止 tio
		boolean result = tioClient.stop();
		// 3. 优雅停止 mqtt 工作线程
		result &= ThreadUtils.shutdownExecutor(mqttExecutor, config.getShutdownTimeoutSec(), "mqttExecutor");
		logger.info("MqttClient stop result:{}", result);
		// 4. 清理 session
		this.clientSession.clean();
		// 自建的时间轮随客户端一起停止（外部传入的共享实例不关）
		if (config.isTaskServiceOwned()) {
			this.taskService.stop();
		}
		return result;
	}

	/**
	 * 获取 TioClient
	 *
	 * @return TioClient
	 */
	public TioClient getTioClient() {
		return tioClient;
	}

	/**
	 * 获取配置
	 *
	 * @return MqttClientCreator
	 */
	public MqttClientCreator getClientCreator() {
		return config;
	}

	/**
	 * 获取 ClientTioConfig
	 *
	 * @return ClientTioConfig
	 */
	public TioClientConfig getClientTioConfig() {
		return clientTioConfig;
	}

	/**
	 * 获取 ClientChannelContext
	 *
	 * @return ClientChannelContext
	 */
	public ClientChannelContext getContext() {
		// 快路径：缓存未关闭且未移除，直接返回
		if (isValid(this.context)) {
			return this.context;
		}
		synchronized (this) {
			// 双重检查，避免并发下重复执行 getConnecteds
			if (!isValid(this.context)) {
				Set<ChannelContext> contextSet = Tio.getConnecteds(clientTioConfig);
				if (contextSet == null || contextSet.isEmpty()) {
					this.context = null;
				} else {
					this.context = (ClientChannelContext) contextSet.iterator().next();
				}
			}
		}
		return this.context;
	}

	/**
	 * 记录最近一次的连接上下文，供无参重连复用。
	 *
	 * @param context ClientChannelContext
	 */
	void rememberContext(ClientChannelContext context) {
		if (context != null) {
			this.lastContext = context;
			this.context = context;
		}
	}

	/**
	 * 判断缓存的 context 是否仍然有效（未关闭且未移除）
	 *
	 * @param context ClientChannelContext
	 * @return 是否有效
	 */
	private static boolean isValid(ClientChannelContext context) {
		return context != null && !context.isClosed() && !context.isRemoved();
	}

	/**
	 * 判断客户端跟服务端是否连接
	 *
	 * @return 是否已经连接成功
	 */
	public boolean isConnected() {
		ClientChannelContext channelContext = getContext();
		return channelContext != null && channelContext.isAccepted();
	}

	/**
	 * PR10：获取 Topic Alias 管理器（spec 3.3.2.3.4）。
	 *
	 * @return TopicAliasManager
	 */
	public MqttTopicAliasManager getTopicAliasManager() {
		return topicAliasManager;
	}

	/**
	 * PR10：替换 Topic Alias 管理器。
	 * <p>业务方可自定义分配策略（覆盖 {@link MqttTopicAliasManager#allocateAlias}）。
	 *
	 * @param topicAliasManager 自定义 TopicAliasManager
	 */
	public void setTopicAliasManager(MqttTopicAliasManager topicAliasManager) {
		this.topicAliasManager = Objects.requireNonNull(topicAliasManager, "topicAliasManager is null");
		this.config.setTopicAliasManager(this.topicAliasManager);
	}

	/**
	 * PR10：获取 Subscription Identifier 管理器（spec 3.3.2.3.6）。
	 *
	 * @return SubscriptionIdManager
	 */
	public MqttSubscriptionIdManager getSubscriptionIdManager() {
		return subscriptionIdManager;
	}

	/**
	 * PR10：MQTT 5 Topic Alias 注入（publish 前调用）。
	 * <p>仅当协议版本为 MQTT 5 时启用，避免污染 MQTT 3.x 路径。
	 */
	private void applyTopicAlias(MqttPublishBuilder builder) {
		if (!MqttCodecUtil.isMqtt5(this.context)) {
			return;
		}
		MqttProperties properties = builder.getProperties();
		if (properties == null || properties == MqttProperties.NO_PROPERTIES) {
			properties = new MqttProperties();
			builder.properties(properties);
		}
		topicAliasManager.apply(builder, properties);
	}

	/**
	 * PR10：MQTT 5 Subscription Identifier 自动附加（subscribe 前调用，spec 3.3.2.3.6）。
	 * <p>仅当协议版本为 MQTT 5 时启用；用户显式传入的 properties 中的 Subscription Identifier 优先。
	 * <p>分配规则：
	 * <ol>
	 *     <li>用户已设置 Subscription Identifier → 尊重之；</li>
	 *     <li>用户未设置 → 分配下一个 ID 并追加到 properties。</li>
	 * </ol>
	 *
	 * @param properties 原始 properties
	 * @return 处理后的 properties（MQTT 5 时返回新拷贝，其它版本原样返回）
	 */
	private MqttProperties applySubscriptionIdentifier(MqttProperties properties) {
		// 仅当协议版本为 MQTT 5 时启用
		MqttVersion version = config.getVersion();
		if (version != MqttVersion.MQTT_5) {
			return properties == null ? MqttProperties.NO_PROPERTIES : properties;
		}
		// 拷贝后再追加自动分配的 id：入参可能是不可变的 NO_PROPERTIES，
		// 且复用同一 properties 对象的多次 subscribe() 会共用首次分配的 id
		MqttProperties out = new MqttProperties();
		if (properties != null && properties != MqttProperties.NO_PROPERTIES) {
			properties.listAll().forEach(out::add);
		}
		Integer existing = out.getPropertyValue(MqttPropertyType.SUBSCRIPTION_IDENTIFIER);
		if (existing == null && config.isSubscriptionIdentifiersAvailable()) {
			int newId = subscriptionIdManager.nextId();
			out.add(new IntegerProperty(MqttPropertyType.SUBSCRIPTION_IDENTIFIER, newId));
			logger.debug("Subscription Identifier auto-allocated: {}", newId);
		}
		return out;
	}

	/**
	 * 判断客户端跟服务端是否断开连接
	 *
	 * @return 是否断连
	 */
	public boolean isDisconnected() {
		return !isConnected();
	}

	@Override
	public MqttClient getMqttClient() {
		return this;
	}
}

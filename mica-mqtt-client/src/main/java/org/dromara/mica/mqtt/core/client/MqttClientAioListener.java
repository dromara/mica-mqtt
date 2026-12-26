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
import net.dreamlu.mica.net.client.DefaultTioClientListener;
import net.dreamlu.mica.net.client.TioClient;
import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import org.dromara.mica.mqtt.codec.MqttCodecUtil;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.dromara.mica.mqtt.codec.message.MqttConnectMessage;
import org.dromara.mica.mqtt.codec.message.builder.MqttConnectBuilder;
import org.dromara.mica.mqtt.codec.properties.IntegerProperty;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.channels.AsynchronousSocketChannel;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * mqtt 客户端监听器
 *
 * @author L.cm
 */
public class MqttClientAioListener extends DefaultTioClientListener {
	private static final Logger logger = LoggerFactory.getLogger(MqttClientAioListener.class);
	private final MqttClientCreator clientCreator;
	private final IMqttClientConnectListener connectListener;
	private final ExecutorService executor;
	/**
	 * 是否启用 CONNACK 握手超时，connectTest 自带等待期限，不需要握手超时
	 */
	private final boolean connAckTimeoutEnabled;
	private TioClient tioClient;
	private MqttClient mqttClient;

	public MqttClientAioListener(MqttClientCreator clientCreator) {
		this(clientCreator, true);
	}

	MqttClientAioListener(MqttClientCreator clientCreator, boolean connAckTimeoutEnabled) {
		this.clientCreator = clientCreator;
		this.connectListener = clientCreator.getConnectListener();
		this.executor = clientCreator.getMqttExecutor();
		this.connAckTimeoutEnabled = connAckTimeoutEnabled;
	}

	void setTioClient(TioClient tioClient) {
		this.tioClient = tioClient;
	}

	/**
	 * 设置客户端实例，用于记录连接上下文（无参重连时复用）。
	 *
	 * @param mqttClient MqttClient
	 */
	void setMqttClient(MqttClient mqttClient) {
		this.mqttClient = mqttClient;
	}

	@Override
	public void onAfterConnected(ChannelContext context, boolean isConnected, boolean isReconnect) {
		logger.info("MqttClient onAfterConnected context:{} isConnected:{} isReconnect:{}", context, isConnected, isReconnect);
		if (isConnected) {
			// 记录连接上下文：断开后 getContext() 拿不到，无参重连要靠它发起新连接
			if (mqttClient != null && context instanceof ClientChannelContext) {
				mqttClient.rememberContext((ClientChannelContext) context);
			}
			// Topic Alias 映射的生命周期是网络连接，而不是 MQTT session。
			// 在收到本次连接的 CONNACK 前保持禁用，避免复用旧连接的空 topic 消息。
			clientCreator.getTopicAliasManager().reset(0);
			clientCreator.setSubscriptionIdentifiersAvailable(true);
			MqttConnectMessage connectMessage = getConnectMessage(this.clientCreator);
			Integer inboundTopicAliasMaximum = connectMessage.variableHeader().properties()
				.getPropertyValue(MqttPropertyType.TOPIC_ALIAS_MAXIMUM);
			MqttCodecUtil.setInboundTopicAliasMaximum(context,
				inboundTopicAliasMaximum == null ? 0 : inboundTopicAliasMaximum);
			// 重连时，发送 mqtt 连接消息
			boolean result = Tio.bSend(context, connectMessage);
			logger.info("MqttClient reconnect send connect result:{}", result);
			if (result) {
				scheduleConnAckTimeout(context);
			} else {
				// 如果重连未成功，直接关闭连接，等待后续重连
				Tio.close(context, "MqttClient reconnect send fail.");
			}
		} else {
			Tio.close(context, "MqttClient connect fail.");
		}
	}

	private void scheduleConnAckTimeout(ChannelContext context) {
		if (!connAckTimeoutEnabled) {
			// connectTest 自带等待期限，由调用方决定等多久，不启用握手超时
			return;
		}
		Integer connAckTimeout = clientCreator.getConnAckTimeout();
		if (connAckTimeout == null) {
			connAckTimeout = MqttClientCreator.DEFAULT_CONN_ACK_TIMEOUT;
		}
		if (connAckTimeout <= 0) {
			// 不等待 broker 响应，握手卡死时也不会主动断开连接
			return;
		}
		AsynchronousSocketChannel socket = context.asynchronousSocketChannel;
		tioClient.scheduleOnce(() -> {
			// 已完成握手或已替换的连接，不能由旧超时任务关闭。
			// socket 身份比对 + isClosed 一起保证不会误关新连接：重连只在连接已关闭时才会发起，
			// 而 socket 的替换发生在 setClosed(false) 之前，因此 isClosed=false 时不存在正在进行的 socket 替换。
			// 这里不再额外加锁：Tio.close 内部已用 closeLock.writeLock().tryLock() 做了保护，
			// 抢不到锁说明正在重连（届时新 socket 自带超时任务），直接放弃即可，
			// 避免阻塞单线程的定时器（ClientReConnTask 同步重连时最长持有该锁 2 秒）。
			if (context.asynchronousSocketChannel == socket && !context.isClosed() && !context.isRemoved() && !context.isAccepted()) {
				Tio.close(context, "MqttClient CONNACK timeout.");
			}
		}, TimeUnit.SECONDS.toMillis(connAckTimeout));
	}

	@Override
	public void onBeforeClose(ChannelContext context, Throwable throwable, String remark, boolean isRemove) {
		context.setAccepted(false);
		// 先判断是否配置监听
		if (connectListener == null) {
			return;
		}
		// 2. 触发客户断开连接事件
		executor.submit(() -> {
			try {
				connectListener.onDisconnect(context, throwable, remark, isRemove);
			} catch (Throwable e) {
				logger.error(e.getMessage(), e);
			}
		});
	}

	/**
	 * 构造连接消息
	 *
	 * @param mqttClientCreator MqttClientCreator
	 * @return MqttConnectMessage
	 */
	private static MqttConnectMessage getConnectMessage(MqttClientCreator mqttClientCreator) {
		MqttWillMessage willMessage = mqttClientCreator.getWillMessage();
		MqttVersion version = mqttClientCreator.getVersion();
		int keepAliveSecs = mqttClientCreator.getKeepAliveSecs();
		// 1. 建立连接后发送 mqtt 连接的消息
		MqttConnectBuilder builder = MqttConnectMessage.builder()
			.clientId(mqttClientCreator.getClientId())
			.username(mqttClientCreator.getUsername())
			.cleanStart(mqttClientCreator.isCleanStart())
			.protocolVersion(version)
			// 心跳
			.keepAlive(keepAliveSecs > 0 ? keepAliveSecs : MqttClientCreator.DEFAULT_KEEP_ALIVE_SECS)
			.willFlag(willMessage != null);
		// 2. 密码
		String password = mqttClientCreator.getPassword();
		if (StrUtil.isNotBlank(password)) {
			builder.password(password.getBytes(StandardCharsets.UTF_8));
		}
		// 3. 遗嘱消息
		if (willMessage != null) {
			builder.willTopic(willMessage.getTopic())
				.willMessage(willMessage.getMessage())
				.willRetain(willMessage.isRetain())
				.willQoS(willMessage.getQos())
				.willProperties(willMessage.getWillProperties());
		}
		// 4. mqtt5 特性
		if (MqttVersion.MQTT_5 == version) {
			MqttProperties properties = mqttClientCreator.getProperties();
			// Session Expiry Interval
			Integer sessionExpiryInterval = mqttClientCreator.getSessionExpiryIntervalSecs();
			if (sessionExpiryInterval != null && sessionExpiryInterval > 0) {
				// 拷贝后再追加：NO_PROPERTIES 不可变，且 creator 持有的对象会被多次连接复用
				MqttProperties copy = new MqttProperties();
				if (properties != null && properties != MqttProperties.NO_PROPERTIES) {
					properties.listAll().forEach(copy::add);
				}
				copy.add(new IntegerProperty(MqttPropertyType.SESSION_EXPIRY_INTERVAL, sessionExpiryInterval));
				properties = copy;
			}
			if (properties != null) {
				builder.properties(properties);
			}
		}
		return builder.build();
	}

}

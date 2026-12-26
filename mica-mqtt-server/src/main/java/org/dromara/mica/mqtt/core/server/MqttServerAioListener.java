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

package org.dromara.mica.mqtt.core.server;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.server.DefaultTioServerListener;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.server.event.IMqttConnectStatusListener;
import org.dromara.mica.mqtt.core.server.model.Message;
import org.dromara.mica.mqtt.core.server.pipeline.IMqttMessagePipeline;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.SessionExpireScheduler;
import org.dromara.mica.mqtt.core.server.store.IMqttMessageStore;
import org.dromara.mica.mqtt.core.server.will.WillDelayScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.ExecutorService;

/**
 * mqtt 服务监听
 *
 * @author L.cm
 */
public class MqttServerAioListener extends DefaultTioServerListener {
	private static final Logger logger = LoggerFactory.getLogger(MqttServerAioListener.class);
	private final ExecutorService executor;
	private final IMqttMessageStore messageStore;
	private final IMqttSessionManager sessionManager;
	private final IMqttMessagePipeline messagePipeline;
	private final IMqttConnectStatusListener connectStatusListener;
	private final MqttMessageInterceptors messageInterceptors;
	private final WillDelayScheduler willDelayScheduler;
	private final SessionExpireScheduler sessionExpireScheduler;

	public MqttServerAioListener(MqttServerCreator serverCreator) {
		this.executor = serverCreator.getMqttExecutor();
		this.messageStore = serverCreator.getMessageStore();
		this.sessionManager = serverCreator.getSessionManager();
		this.messagePipeline = serverCreator.getMessagePipeline();
		this.connectStatusListener = serverCreator.getConnectStatusListener();
		this.messageInterceptors = serverCreator.getMessageInterceptors();
		this.willDelayScheduler = serverCreator.getWillDelayScheduler();
		this.sessionExpireScheduler = serverCreator.getSessionExpireScheduler();
	}

	@Override
	public boolean onHeartbeatTimeout(ChannelContext context, long interval, int heartbeatTimeoutCount) {
		String clientId = context.getBsId();
		logger.info("Mqtt HeartbeatTimeout clientId:{} interval:{} count:{}", clientId, interval, heartbeatTimeoutCount);
		return false;
	}

	@Override
	public void onAfterConnected(ChannelContext context, boolean isConnected, boolean isReconnect) throws Exception {
		messageInterceptors.onAfterConnected(context, isConnected, isReconnect);
	}

	@Override
	public void onBeforeClose(ChannelContext context, Throwable throwable, String remark, boolean isRemove) {
		// 标记认证为 false
		context.setAccepted(false);
		// 1. 业务 id
		String clientId = context.getBsId();
		// 2. 判断是否正常断开
		boolean isNotNormalDisconnect = !context.isBizStatus();
		context.setBizStatus(false);
		if (isNotNormalDisconnect || throwable != null) {
			// 避免网络异常时短期照成大量异常打印，会导致内存突增
			if (throwable instanceof IOException) {
				logger.error("Mqtt server close clientId:{}, remark:{} isRemove:{} error:{}", clientId, remark, isRemove, throwable.getMessage());
			} else {
				logger.error("Mqtt server close clientId:{}, remark:{} isRemove:{}", clientId, remark, isRemove, throwable);
			}
		} else {
			logger.info("Mqtt server close clientId:{} remark:{} isRemove:{}", clientId, remark, isRemove);
		}
		// 3. 业务 id 不能为空
		if (StrUtil.isBlank(clientId)) {
			return;
		}
		// 4. 对于异常断开连接，处理遗嘱消息
		// MQTT 5.0 Will Delay Interval（spec 3.1.3.5）：客户端声明了延迟时，
		// 延迟从网络连接关闭时开始计时，取"延迟到期"与"会话结束"中较早者。
		if (isNotNormalDisconnect && context.getCloseCode() != ChannelContext.CloseCode.KICK_EACH_OTHER) {
			publishWillMessage(clientId, context.getId());
		}
		// 5. 会话处理
		// 归属校验：互踢场景下旧连接的关闭回调可能晚于新连接的 CONNECT，
		// 只有仍是会话归属的连接才允许改动会话状态，避免误删刚建立的新会话。
		ChannelContext.CloseCode closeCode = context.getCloseCode();
		if (closeCode != ChannelContext.CloseCode.KICK_EACH_OTHER
			&& sessionManager.isSessionOwner(clientId, context.getId())) {
			if (sessionManager.isPersistentSession(clientId)) {
				// 持久会话：只停掉持有已关闭连接的重传定时器，保留在途消息等重连重发
				stopRetransmission(clientId);
				cleanSession(clientId);
			} else {
				cleanSession(clientId);
			}
		}
		// 6. 下线事件
		notify(context, clientId, remark);
	}

	/**
	 * 异常断开时发布遗嘱消息（spec 3.1.3.5）。
	 * <p>
	 * 1. 归属校验：会话已被新连接接管时（互踢），旧连接的关闭回调不能发布新连接的遗嘱；
	 * 2. 延迟发送：客户端声明了 Will Delay Interval 时，从断线时刻开始计时；
	 * 3. 客户端在延迟窗口内重连，CONNECT 会撤销待发任务，遗嘱不会重复发布。
	 *
	 * @param clientId     客户端 ID
	 * @param connectionId 当前连接的 id（ChannelContext#getId）
	 */
	private void publishWillMessage(String clientId, String connectionId) {
		// 归属校验：会话已被新连接接管，旧连接不再拥有该遗嘱
		if (!sessionManager.isSessionOwner(clientId, connectionId)) {
			logger.debug("Will message skipped - clientId:{} session taken over by another connection.", clientId);
			return;
		}
		long delayMillis = resolveWillDelayMillis(clientId);
		if (delayMillis <= 0) {
			sendWillMessage(clientId);
			return;
		}
		willDelayScheduler.clearDelay(clientId);
		willDelayScheduler.schedule(clientId, delayMillis, () -> sendWillMessage(clientId));
		logger.debug("Will message delayed - clientId:{} delayMillis:{}", clientId, delayMillis);
	}

	/**
	 * 计算遗嘱延迟时长：取 Will Delay Interval 与会话剩余期限中较早者。
	 * <p>
	 * 非持久会话在断开时会话立即结束（spec 3.1.2.11.2），遗嘱随之立即发布。
	 *
	 * @param clientId 客户端 ID
	 * @return 延迟时长（毫秒），0 表示立即发布
	 */
	private long resolveWillDelayMillis(String clientId) {
		long delayMillis = willDelayScheduler.getDelayMillis(clientId);
		if (delayMillis <= 0) {
			return 0L;
		}
		if (!sessionManager.isPersistentSession(clientId)) {
			return 0L;
		}
		int expirySeconds = sessionManager.getSessionExpiryInterval(clientId);
		if (expirySeconds > 0) {
			// 会话先结束 → 遗嘱在会话结束时发布
			delayMillis = Math.min(delayMillis, expirySeconds * 1000L);
		}
		return delayMillis;
	}

	private void sendWillMessage(String clientId) {
		// 发送遗嘱消息
		try {
			Message willMessage = messageStore.getWillMessage(clientId);
			if (willMessage == null) {
				return;
			}
			// 异步处理遗嘱消息，避免阻塞断连流程和级联影响
			executor.execute(() -> {
				try {
					boolean result = messagePipeline.handle(willMessage);
					logger.debug("Mqtt server clientId:{} send willMessage result:{}.", clientId, result);
					// 清理遗嘱消息
					messageStore.clearWillMessage(clientId);
				} catch (Throwable e) {
					logger.error("Mqtt server clientId:{} send willMessage async error.", clientId, e);
				}
			});
		} catch (Throwable throwable) {
			logger.error("Mqtt server clientId:{} send willMessage error.", clientId, throwable);
		}
	}

	/**
	 * 停止该会话所有在途消息的重传定时器。
	 * <p>
	 * 只停定时器，不删除在途消息：持久会话重连时这些消息需要以 DUP=1 重发。
	 */
	private void stopRetransmission(String clientId) {
		try {
			for (MqttPendingPublish pendingPublish : sessionManager.getPendingPublishes(clientId)) {
				pendingPublish.onPubAckReceived();
				pendingPublish.onPubCompReceived();
			}
		} catch (Throwable throwable) {
			logger.error("Mqtt server clientId:{} stop retransmission error.", clientId, throwable);
		}
	}

	private void cleanSession(String clientId) {
		try {
			// 会话是否保留由持久标志决定（MQTT 3.1.1：Clean Session = false；
			// MQTT 5.0：Session Expiry Interval > 0），不能再用"过期时长 > 0"反推，
			// 否则永久会话（时长归一化为 0）断开即被误删。
			if (sessionManager.isPersistentSession(clientId)) {
				int expirySeconds = sessionManager.getSessionExpiryInterval(clientId);
				if (expirySeconds > 0) {
					// 有限期会话：标记过期时间并调度清理，到期后由 SessionExpireScheduler 回收
					sessionManager.markSessionExpiry(clientId);
					sessionExpireScheduler.scheduleExpire(clientId, expirySeconds);
				}
				// 过期时长为 0 表示永久保留，不调度过期任务
				return;
			}
			sessionManager.remove(clientId);
		} catch (Throwable throwable) {
			logger.error("Mqtt server clientId:{} session clean error.", clientId, throwable);
		}
	}

	private void notify(ChannelContext context, String clientId, String remark) {
		String username = context.getUserId();
		try {
			connectStatusListener.offline(context, clientId, username, remark);
		} catch (Throwable throwable) {
			logger.error("Mqtt server clientId:{} offline notify error.", clientId, throwable);
		}
	}

	@Override
	public void onAfterSent(ChannelContext context, Packet packet, boolean isSentSuccess) throws Exception {
		if (packet instanceof MqttMessage) {
			messageInterceptors.onAfterSent(context, (MqttMessage) packet, isSentSuccess);
		}
	}

	@Override
	public void onAfterReceivedBytes(ChannelContext context, int receivedBytes) throws Exception {
		messageInterceptors.onAfterReceivedBytes(context, receivedBytes);
	}

	@Override
	public void onAfterDecoded(ChannelContext context, Packet packet, int packetSize) throws Exception {
		if (packet instanceof MqttMessage) {
			messageInterceptors.onAfterDecoded(context, (MqttMessage) packet, packetSize);
		}
	}

	@Override
	public void onAfterHandled(ChannelContext context, Packet packet, long cost) throws Exception {
		if (packet instanceof MqttMessage) {
			messageInterceptors.onAfterHandled(context, (MqttMessage) packet, cost);
		}
	}

}
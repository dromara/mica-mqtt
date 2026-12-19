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
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttCodecUtil;
import org.dromara.mica.mqtt.codec.MqttMessageType;
import org.dromara.mica.mqtt.codec.codes.MqttDisconnectReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.header.MqttReasonCodeAndPropertiesVariableHeader;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.dromara.mica.mqtt.core.server.MqttServerCreator;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.MqttSessionState;
import org.dromara.mica.mqtt.core.server.session.SessionExpireScheduler;
import org.dromara.mica.mqtt.core.server.store.IMqttMessageStore;
import org.dromara.mica.mqtt.core.server.will.WillDelayScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;

/**
 * DISCONNECT 消息处理器。
 *
 * @author L.cm
 */
public class MqttDisConnectHandler extends AbstractMqttMessageHandler {
	private static final Logger logger = LoggerFactory.getLogger(MqttDisConnectHandler.class);
	private final WillDelayScheduler willDelayScheduler;
	private final SessionExpireScheduler sessionExpireScheduler;
	private final IMqttMessageStore messageStore;

	public MqttDisConnectHandler(MqttServerCreator serverCreator,
							 ExecutorService executor,
							 TimerTaskService taskService) {
		super(serverCreator, executor, taskService);
		this.willDelayScheduler = serverCreator.getWillDelayScheduler();
		this.sessionExpireScheduler = serverCreator.getSessionExpireScheduler();
		this.messageStore = serverCreator.getMessageStore();
	}

	@Override
	public MqttMessageType[] messageTypes() {
		return new MqttMessageType[]{MqttMessageType.DISCONNECT};
	}

	@Override
	public void handle(ChannelContext context, MqttMessage message) {
		String clientId = context.getBsId();
		byte reasonCode = getReasonCode(message);
		if (reasonCode == MqttDisconnectReasonCode.NORMAL.value()) {
			logger.info("DisConnect - clientId:{} contextId:{} reasonCode:0x{}", clientId, context.getId(), Integer.toHexString(reasonCode & 0xFF));
		} else {
			logger.warn("DisConnect - clientId:{} contextId:{} reasonCode:0x{}", clientId, context.getId(), Integer.toHexString(reasonCode & 0xFF));
		}
		// MQTT 5.0 Will Delay Interval（spec 3.1.3.5.3 / 3.14）：
		// 只有 NORMAL(0x00) 是"正常断开、不发遗嘱"；0x04 (Disconnect with Will Message)
		// 明确要求发送遗嘱，其它错误原因码属于非正常断开，同样要发遗嘱。
		boolean normalDisconnect = reasonCode == MqttDisconnectReasonCode.NORMAL.value();
		if (normalDisconnect) {
			willDelayScheduler.cancel(clientId);
			// spec 3.1.3: 正常 DISCONNECT 后遗嘱消息不应再发送，必须清理，
			// 否则残留的 will 会在后续异常断开时被错发给订阅者。
			if (StrUtil.isNotBlank(clientId)) {
				messageStore.clearWillMessage(clientId);
			}
		}
		// MQTT 5.0：客户端可以在 DISCONNECT 中更新 Session Expiry Interval（spec 3.14.2.2）
		applyDisconnectSessionExpiry(context, clientId, message);
		// PR9（P2.8）：正常断开且未声明 Clean Start、且 Session Expiry Interval > 0 时
		// 调度会话过期任务；否则立即清理（保持 MQTT 3.x 与 MQTT 5 cleanStart=true 的"立即清理"语义）。
		// DISCONNECT 一定走正常路径（由 MqttDisConnectHandler 兜底），业务方主动关闭的断开也会经过这里。
		// 注意：本 handler 仅处理 DISCONNECT 报文级别的断开；底层 channel 异常断开由 MqttServerAioListener.onBeforeClose 处理。
		// 实际场景中两种断开都会调用 sessionManager.remove(...) 或等待 SessionExpireScheduler 触发清理。
		scheduleSessionExpiryOnNormalDisconnect(clientId);
		// bizStatus = true 表示"已正常处理，关闭时不要再走遗嘱流程"。
		// 只有 0x00 才置 true；0x04 与其它原因码保持 false，让 onBeforeClose 进入遗嘱发送分支。
		context.setBizStatus(normalDisconnect);
		Tio.remove(context, "Mqtt DisConnect");
	}

	/**
	 * 应用 DISCONNECT 中的 Session Expiry Interval（spec 3.14.2.2）。
	 * <p>
	 * - 缺省时沿用 CONNECT 中的值；
	 * - CONNECT 中为 0 时，DISCONNECT 再声明非零值属于协议错误，这里忽略；
	 * - 其余情况以 DISCONNECT 中的值为准（0 表示断开后会话立即结束）。
	 *
	 * @param context  连接上下文
	 * @param clientId 客户端 ID
	 * @param message  DISCONNECT 报文
	 */
	private void applyDisconnectSessionExpiry(ChannelContext context, String clientId, MqttMessage message) {
		try {
			if (!MqttCodecUtil.isMqtt5(context)) {
				return;
			}
			Object variableHeader = message.variableHeader();
			if (!(variableHeader instanceof MqttReasonCodeAndPropertiesVariableHeader)) {
				return;
			}
			Integer declared = ((MqttReasonCodeAndPropertiesVariableHeader) variableHeader).properties()
				.<Integer>getPropertyValue(MqttPropertyType.SESSION_EXPIRY_INTERVAL);
			if (declared == null) {
				return;
			}
			long value = Integer.toUnsignedLong(declared);
			IMqttSessionManager sessionManager = serverCreator.getSessionManager();
			if (!sessionManager.isPersistentSession(clientId)) {
				// CONNECT 中 Session Expiry Interval 为 0：会话在连接关闭时即结束，
				// DISCONNECT 再声明非零值属于协议错误（spec 3.14.2.2），忽略即可
				if (value != 0L) {
					logger.warn("Disconnect session expiry ignored - clientId:{} connect expiry was 0, disconnect expiry:{}",
						clientId, value);
				}
				return;
			}
			// 0 与 0xFFFFFFFF 都表示"不自动过期"，由 persistent 区分"永久保留"与"断开即删除"
			int normalisedExpiry = (value <= 0L || value >= MqttSessionState.NEVER_EXPIRE_SECONDS)
				? 0
				: (int) value;
			sessionManager.bindSession(clientId, context.getId(), sessionManager.isCleanStart(clientId),
				value > 0L, normalisedExpiry);
			if (logger.isDebugEnabled()) {
				logger.debug("Disconnect session expiry applied - clientId:{} expirySeconds:{}", clientId, normalisedExpiry);
			}
		} catch (Throwable throwable) {
			logger.error("Mqtt server clientId:{} apply disconnect session expiry error.", clientId, throwable);
		}
	}

	/**
	 * PR9：正常 DISCONNECT 时根据 session state 决定是立即清理还是调度过期。
	 */
	private void scheduleSessionExpiryOnNormalDisconnect(String clientId) {
		IMqttSessionManager sessionManager = serverCreator.getSessionManager();
		// 会话是否保留由持久标志决定（MQTT 3.1.1：Clean Session = false；
		// MQTT 5.0：Session Expiry Interval > 0），不能再用"过期时长 > 0"反推，
		// 否则永久会话（时长归一化为 0）断开即被误删。
		if (!sessionManager.isPersistentSession(clientId)) {
			// 非持久会话：立即清理。
			// 底层 Tio.remove 会触发 MqttServerAioListener.onBeforeClose 的清理路径。
			return;
		}
		int expirySeconds = sessionManager.getSessionExpiryInterval(clientId);
		if (expirySeconds <= 0) {
			// 永久会话：不调度过期任务
			return;
		}
		// 调度过期任务。sessionExpireScheduler 内部已做旧任务取消与并发安全。
		sessionManager.markSessionExpiry(clientId);
		sessionExpireScheduler.scheduleExpire(clientId, expirySeconds);
		if (logger.isDebugEnabled()) {
			logger.debug("Session Expire scheduled - clientId:{} seconds:{}", clientId, expirySeconds);
		}
	}

	private byte getReasonCode(MqttMessage message) {
		Object variableHeader = message.variableHeader();
		if (variableHeader instanceof MqttReasonCodeAndPropertiesVariableHeader) {
			return ((MqttReasonCodeAndPropertiesVariableHeader) variableHeader).reasonCode();
		}
		// MQTT 3.x DISCONNECT 只有固定头；统一按正常断开处理。
		return MqttDisconnectReasonCode.NORMAL.value();
	}
}

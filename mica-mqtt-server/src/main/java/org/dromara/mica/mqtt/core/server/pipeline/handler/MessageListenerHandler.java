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

package org.dromara.mica.mqtt.core.server.pipeline.handler;

import org.dromara.mica.mqtt.core.server.event.IMqttMessageListener;
import org.dromara.mica.mqtt.core.server.pipeline.MqttPublishPipelineHandler;
import org.dromara.mica.mqtt.core.server.pipeline.PublishContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 消息监听器处理器
 * <p>
 * 同步执行，避免二次 submit 到线程池，减少队列积压和内存占用
 *
 * @author L.cm
 */
public class MessageListenerHandler implements MqttPublishPipelineHandler {
	private static final Logger logger = LoggerFactory.getLogger(MessageListenerHandler.class);
	private final IMqttMessageListener messageListener;

	public MessageListenerHandler(IMqttMessageListener messageListener) {
		this.messageListener = messageListener;
	}

	@Override
	public boolean handle(PublishContext context) {
		// 服务端 API 发起的发布不触发消息监听器：监听器代表「客户端上行消息」，
		// 规则动作的 publish 若再次触发监听器会形成循环。
		if (messageListener == null || context.isServerInitiated()) {
			return true;
		}
		try {
			messageListener.onMessage(
				context.getContext(),
				context.getClientId(),
				context.getTopic(),
				context.getQos(),
				context.getPublishMessage()
			);
		} catch (Throwable e) {
			logger.error("Message listener error", e);
		}
		return true;
	}

	@Override
	public int getOrder() {
		return 200; // 消息监听器处理
	}
}

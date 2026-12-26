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

package org.dromara.mica.mqtt.core.server.listener;

import net.dreamlu.mica.net.server.TioServer;
import net.dreamlu.mica.net.server.TioServerConfig;
import org.dromara.mica.mqtt.core.server.MqttServerCreator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * mqtt 协议监听器
 *
 * @author L.cm
 */
public class MqttProtocolListeners {
	private static final Logger logger = LoggerFactory.getLogger(MqttProtocolListeners.class);
	private final List<TioServer> servers;

	public MqttProtocolListeners(MqttServerCreator serverCreator,
						  TioServerConfig mqttServerConfig,
						  List<IMqttProtocolListener> listeners) {
		this.servers = getTioServers(serverCreator, mqttServerConfig, listeners);
	}

	private static List<TioServer> getTioServers(MqttServerCreator serverCreator,
												 TioServerConfig mqttServerConfig,
												 List<IMqttProtocolListener> listeners) {
		List<TioServer> servers = new ArrayList<>();
		for (IMqttProtocolListener listener : listeners) {
			servers.add(listener.config(serverCreator, mqttServerConfig));
		}
		return servers;
	}

	/**
	 * 启动监听器。
	 * <p>
	 * 多协议逐个绑定端口，中途失败时逆序停止已经启动的监听器并释放其资源，
	 * 避免"第二个协议绑定失败，但第一个端口仍可连上并回 CONNACK"的半启动状态。
	 * 原始绑定异常照常抛给发起方。
	 * </p>
	 */
	public void start() {
		List<TioServer> started = new ArrayList<>();
		TioServer failing = null;
		try {
			for (TioServer server : servers) {
				failing = server;
				server.start();
				started.add(server);
			}
		} catch (IOException e) {
			String serverConfigName = failing == null ? null : failing.getServerConfig().getName();
			for (int i = started.size() - 1; i >= 0; i--) {
				TioServer server = started.get(i);
				try {
					server.stop();
				} catch (Throwable stopError) {
					logger.warn("{} stop after failed start error.", server.getServerConfig().getName(), stopError);
				}
			}
			String message = (serverConfigName == null ? "Mqtt protocol" : serverConfigName) + " start fail, already started listeners rolled back.";
			throw new IllegalStateException(message, e);
		} catch (RuntimeException e) {
			for (int i = started.size() - 1; i >= 0; i--) {
				try {
					started.get(i).stop();
				} catch (Throwable stopError) {
					logger.warn("stop after failed start error.", stopError);
				}
			}
			throw e;
		}
	}

	/**
	 * 停止监听器
	 *
	 * @return 是否停止
	 */
	public boolean stop() {
		boolean result = true;
		for (TioServer server : servers) {
			result &= server.stop();
			logger.info("{} stop result:{}", server.getServerConfig().getName(), result);
		}
		return result;
	}
}

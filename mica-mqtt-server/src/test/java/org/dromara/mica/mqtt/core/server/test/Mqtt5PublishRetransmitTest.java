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

package org.dromara.mica.mqtt.core.server.test;

import net.dreamlu.mica.net.client.ClientChannelContext;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.core.client.MqttClient;
import org.dromara.mica.mqtt.core.server.MqttServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * MQTT 5 下行重发回归测试：
 * <p>
 * 同一连接上，服务端不按定时器重复发 PUBLISH（spec 4.4）：
 * 客户端暂不确认时，跨过重试周期也只能收到一条 PUBLISH。
 * <p>
 * 用裸 TCP 客户端模拟"只收不回 PUBACK"的场景：mica-mqtt 客户端会自动确认，
 * 无法覆盖该路径。
 */
class Mqtt5PublishRetransmitTest {

	private static int port;
	private static MqttServer server;
	private static final String TOPIC = "retransmit/topic";
	/**
	 * 服务端重试间隔 10 秒，跨过第一个周期即可判断是否重复下发
	 */
	private static final long OBSERVE_MILLIS = 13_000L;

	@BeforeAll
	static void setUpAll() {
		port = findFreePort();
		server = MqttServer.create()
			.enableMqtt(port)
			.statEnable(false)
			.start();
	}

	@AfterAll
	static void tearDownAll() {
		if (server != null) {
			server.stop();
		}
	}

	@Test
	@Timeout(60)
	void mqtt5_doesNotResendPublishOnSameConnection() throws Exception {
		try (Socket socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(5000);
			OutputStream out = socket.getOutputStream();
			DataInputStream in = new DataInputStream(socket.getInputStream());

			// CONNECT（MQTT 5.0，clean start）
			out.write(connectPacket("retransmit-client"));
			out.flush();
			int[] connAck = readPacket(in);
			Assertions.assertEquals(0x20, connAck[0], "server should answer CONNACK");
			Assertions.assertEquals(0, connAck[2], "server should accept the connection, reason code=" + connAck[2]);

			// SUBSCRIBE（QoS 1）
			out.write(subscribePacket("retransmit-client-sub", TOPIC));
			out.flush();
			int[] subAck = readPacket(in);
			Assertions.assertEquals(0x90, subAck[0], "server should answer SUBACK, but got type="
				+ subAck[0] + " body=" + java.util.Arrays.toString(java.util.Arrays.copyOfRange(subAck, 1, subAck.length)));

			// 另一个客户端发布 QoS 1 消息
			MqttClient publisher = awaitConnected("retransmit-pub-" + System.nanoTime());
			publisher.publish(TOPIC, "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1, false);

			// 只收不回 PUBACK：跨过重试周期后统计收到的 PUBLISH 数量
			int publishCount = 0;
			long deadline = System.currentTimeMillis() + OBSERVE_MILLIS;
			socket.setSoTimeout(1000);
			while (System.currentTimeMillis() < deadline) {
				int[] packet;
				try {
					packet = readPacket(in);
				} catch (IOException e) {
					continue;
				}
				if ((packet[0] & 0xF0) == 0x30) {
					publishCount++;
				}
			}
			Assertions.assertEquals(1, publishCount,
				"MQTT 5 must not resend PUBLISH on the same connection");
			publisher.stop();
		}
	}

	/**
	 * MQTT 5.0 CONNECT 报文（clean start，keep alive 60 秒）。
	 */
	private static byte[] connectPacket(String clientId) {
		byte[] clientIdBytes = clientId.getBytes(StandardCharsets.UTF_8);
		byte[] body = new byte[13 + clientIdBytes.length];
		int index = 0;
		// 协议名
		body[index++] = 0x00;
		body[index++] = 0x04;
		body[index++] = 'M';
		body[index++] = 'Q';
		body[index++] = 'T';
		body[index++] = 'T';
		// 协议级别 5
		body[index++] = 0x05;
		// 连接标志：clean start
		body[index++] = 0x02;
		// keep alive
		body[index++] = 0x00;
		body[index++] = 0x3C;
		// 属性长度
		body[index++] = 0x00;
		// 负载：client id
		body[index++] = (byte) (clientIdBytes.length >> 8);
		body[index++] = (byte) clientIdBytes.length;
		System.arraycopy(clientIdBytes, 0, body, index, clientIdBytes.length);
		return frame(0x10, body);
	}

	/**
	 * MQTT 5.0 SUBSCRIBE 报文（QoS 1）。
	 */
	private static byte[] subscribePacket(String packetId, String topicFilter) {
		byte[] filterBytes = topicFilter.getBytes(StandardCharsets.UTF_8);
		byte[] body = new byte[4 + 2 + filterBytes.length];
		int index = 0;
		// 报文标识符
		body[index++] = (byte) (packetId.hashCode() >> 8);
		body[index++] = (byte) packetId.hashCode();
		// 属性长度
		body[index++] = 0x00;
		// 负载：主题过滤器 + 订阅选项（QoS 1）
		body[index++] = (byte) (filterBytes.length >> 8);
		body[index++] = (byte) filterBytes.length;
		System.arraycopy(filterBytes, 0, body, index, filterBytes.length);
		index += filterBytes.length;
		body[index] = 0x01;
		return frame(0x82, body);
	}

	/**
	 * 组装固定头 + 剩余长度 + 报文体。
	 */
	private static byte[] frame(int firstByte, byte[] body) {
		byte[] result = new byte[2 + body.length];
		result[0] = (byte) firstByte;
		result[1] = (byte) body.length;
		System.arraycopy(body, 0, result, 2, body.length);
		return result;
	}

	/**
	 * 读取一个完整报文：返回 {首字节, 剩余长度, 报文体首字节, 报文体...}。
	 */
	private static int[] readPacket(DataInputStream in) throws IOException {
		int type = in.readUnsignedByte();
		int multiplier = 1;
		int value = 0;
		int digit;
		do {
			digit = in.readUnsignedByte();
			value += (digit & 0x7F) * multiplier;
			multiplier *= 128;
		} while ((digit & 0x80) != 0);
		byte[] body = new byte[value];
		in.readFully(body);
		int[] result = new int[value + 2];
		result[0] = type;
		result[1] = value;
		for (int i = 0; i < value; i++) {
			result[i + 2] = body[i] & 0xFF;
		}
		return result;
	}

	private static MqttClient awaitConnected(String clientId) {
		MqttClient client = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.connectSync();
		Assertions.assertTrue(waitUntil(() -> {
			ClientChannelContext context = client.getContext();
			return context != null && context.isAccepted();
		}), "clientId:" + clientId + " should become ready after connect");
		return client;
	}

	private static int findFreePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		} catch (IOException e) {
			throw new IllegalStateException("failed to allocate a free port for test", e);
		}
	}

	private static boolean waitUntil(BooleanSupplier condition) {
		long deadline = System.currentTimeMillis() + 5000L;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return true;
			}
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return condition.getAsBoolean();
	}
}

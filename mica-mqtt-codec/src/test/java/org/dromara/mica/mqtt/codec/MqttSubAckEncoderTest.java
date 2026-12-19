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

package org.dromara.mica.mqtt.codec;

import org.dromara.mica.mqtt.codec.codes.MqttSubAckReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttSubAckMessage;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * SUBACK 编码回归测试：拒绝结果按目标协议编码。
 * <p>
 * MQTT 3.1.1 的 SUBACK 只允许 0x00/0x01/0x02/0x80，
 * MQTT 5.0 的细分失败码（0x87/0x8F/0x9E/0xA1/0xA2）在 3.x 下必须统一映射为 0x80。
 */
class MqttSubAckEncoderTest {

	@Test
	void mqtt311SubAckMapsFailureToUnspecifiedError() {
		byte[] encoded = encode(MqttVersion.MQTT_3_1_1,
			MqttSubAckReasonCode.GRANTED_QOS1,
			MqttSubAckReasonCode.NOT_AUTHORIZED,
			MqttSubAckReasonCode.TOPIC_FILTER_INVALID);

		// 90 05 00 01 01 80 80
		assertArrayEquals(new byte[]{(byte) 0x90, 0x05, 0x00, 0x01, 0x01, (byte) 0x80, (byte) 0x80}, encoded);
	}

	@Test
	void mqtt5SubAckKeepsSpecificReasonCode() {
		byte[] encoded = encode(MqttVersion.MQTT_5,
			MqttSubAckReasonCode.GRANTED_QOS1,
			MqttSubAckReasonCode.NOT_AUTHORIZED,
			MqttSubAckReasonCode.TOPIC_FILTER_INVALID);

		// 90 06 00 01 00 01 87 8F
		assertArrayEquals(new byte[]{(byte) 0x90, 0x06, 0x00, 0x01, 0x00, 0x01, (byte) 0x87, (byte) 0x8F}, encoded);
	}

	@Test
	void mqtt311SubAckKeepsGrantedQos() {
		byte[] encoded = encode(MqttVersion.MQTT_3_1_1,
			MqttSubAckReasonCode.GRANTED_QOS0,
			MqttSubAckReasonCode.GRANTED_QOS2);

		// 90 04 00 01 00 02
		assertArrayEquals(new byte[]{(byte) 0x90, 0x04, 0x00, 0x01, 0x00, 0x02}, encoded);
	}

	private static byte[] encode(MqttVersion version, MqttSubAckReasonCode... reasonCodes) {
		MqttSubAckMessage message = MqttSubAckMessage.builder()
			.packetId(1)
			.addReasonCodes(reasonCodes)
			.build();
		ByteBuffer buffer = MqttEncoder.encodeSubAckMessage(version, message);
		return buffer.array();
	}
}

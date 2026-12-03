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

package org.dromara.mica.mqtt.spring.client.config;

import lombok.Getter;
import lombok.Setter;
import net.dreamlu.mica.net.client.task.HeartbeatTimeoutStrategy;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.task.HeartbeatMode;
import org.dromara.mica.mqtt.codec.MqttConstant;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.util.List;

/**
 * MqttClient 配置
 *
 * @author wsq（冷月宫主）
 */
@Getter
@Setter
@ConfigurationProperties(MqttClientProperties.PREFIX)
public class MqttClientProperties {

	/**
	 * 配置前缀
	 */
	public static final String PREFIX = "mqtt.client";
	/**
	 * 是否启用，默认：true
	 */
	private boolean enabled = true;
	/**
	 * 名称，默认：Mica-Mqtt-Client
	 */
	private String name = "Mica-Mqtt-Client";
	/**
	 * 服务端 ip，默认：127.0.0.1
	 */
	private String ip = "127.0.0.1";
	/**
	 * 端口，默认：1883
	 */
	private int port = 1883;
	/**
	 * 用户名
	 */
	private String username;
	/**
	 * 密码
	 */
	private String password;
	/**
	 * 客户端ID
	 */
	private String clientId;
	/**
	 * 超时时间，单位：秒，t-io 配置，可为 null
	 */
	private Integer timeout;
	/**
	 * 等待 MQTT CONNACK 的超时时间，单位：秒，为 null 时使用默认值 10 秒，小于等于 0 表示不等待
	 */
	private Integer connAckTimeout;
	/**
	 * 绑定 ip，绑定网卡，用于多网卡，默认为 null
	 */
	private String bindIp;
	/**
	 * 绑定网卡，网卡名称，和 bindIp 取其一
	 */
	private String bindNetworkInterface;
	/**
	 * 绑定端口，默认为 null，采用随机端口
	 */
	private Integer bindPort;
	/**
	 * 接收数据的 buffer size，默认：8k
	 */
	private DataSize readBufferSize = DataSize.ofBytes(MqttConstant.DEFAULT_MAX_READ_BUFFER_SIZE);
	/**
	 * 消息解析最大 bytes 长度，默认：10M
	 */
	private DataSize maxBytesInMessage = DataSize.ofBytes(MqttConstant.DEFAULT_MAX_BYTES_IN_MESSAGE);
	/**
	 * mqtt 3.1 会校验此参数为 23，为了减少问题设置成了 64
	 */
	private int maxClientIdLength = MqttConstant.DEFAULT_MAX_CLIENT_ID_LENGTH;
	/**
	 * Keep Alive (s)
	 */
	private int keepAliveSecs = 60;
	/**
	 * 心跳模式，支持最后发送或接收心跳时间来计算心跳，默认：最后发送心跳的时间
	 */
	private HeartbeatMode heartbeatMode = HeartbeatMode.LAST_REQ;
	/**
	 * 心跳超时策略，支持发送 PING 和 CLOSE 断开连接，默认：最大努力发送 PING
	 */
	private HeartbeatTimeoutStrategy heartbeatTimeoutStrategy = HeartbeatTimeoutStrategy.PING;
	/**
	 * 自动重连
	 */
	private boolean reconnect = true;
	/**
	 * 重连的间隔时间，单位毫秒，默认：5000
	 */
	private long reInterval = 5000;
	/**
	 * 连续重连次数，当连续重连这么多次都失败时，不再重连。0和负数则一直重连
	 */
	private int retryCount = 0;
	/**
	 * 重连，重新订阅一个批次大小，默认：20
	 */
	private int reSubscribeBatchSize = 20;
	/**
	 * mqtt 协议，默认：MQTT_5
	 */
	private MqttVersion version = MqttVersion.MQTT_5;
	/**
	 * 清除会话
	 * <p>
	 * false 表示如果订阅的客户机断线了，那么要保存其要推送的消息，如果其重新连接时，则将这些消息推送。
	 * true 表示消除，表示客户机是第一次连接，消息所以以前的连接信息。
	 * </p>
	 */
	private boolean cleanStart = true;
	/**
	 * 开启保留 session 时，session 的有效期，默认：0
	 */
	private int sessionExpiryIntervalSecs = 0;
	/**
	 * 遗嘱消息
	 */
	private WillMessage willMessage;
	/**
	 * 全局订阅
	 */
	private List<MqttTopicSubscription> globalSubscribe;
	/**
	 * 是否开启监控，默认：false 不开启，节省内存
	 */
	private boolean statEnable = false;
	/**
	 * debug
	 */
	private boolean debug = false;
	/**
	 * tio 编解码等线程数，默认：3，如果消息量比较大，处理较慢，例如做 emqx 的转发消息处理，可以调大此参数
	 */
	private Integer tioExecutorSize;
	/**
	 * AIO AsynchronousChannelGroup 的线程池，默认：2，如果消息量比较大，处理较慢，例如做 emqx 的转发消息处理，可以调大此参数
	 */
	private Integer groupExecutorSize;
	/**
	 * mqtt 工作线程数，默认：2或CPU核心数（取较大值），如果消息量比较大，处理较慢，例如做 emqx 的转发消息处理，可以调大此参数
	 */
	private Integer mqttExecutorSize;
	/**
	 * mqtt 工作线程数，默认：2，如果消息量比较大，处理较慢，例如做 emqx 的转发消息处理，可以调大此参数
	 */
	@Deprecated
	private Integer bizThreadPoolSize;
	/**
	 * 停止前是否发送 disconnect 消息，默认：true 不会触发遗嘱消息
	 */
	private boolean disconnectBeforeStop = true;
	/**
	 * 是否开启 MQTT 连接前待发送消息队列，默认：false（老版本默认丢弃数据，升级时保持兼容）
	 */
	private boolean pendingPublishQueueEnabled = false;
	/**
	 * MQTT 连接成功前的发布消息队列大小，默认：10
	 */
	private int pendingPublishQueueSize = 10;
	/**
	 * QoS1/2 消息重传次数上限（首次发送之后最多再重传几次），&lt;= 0 表示不重传，默认：5
	 * <p>
	 * 重传次数耗尽不代表消息被丢弃：消息仍保留在客户端 session 中，重连时会补发。
	 */
	private int publishRetryCount = 5;
	/**
	 * QoS1/2 消息重传间隔（秒），默认：10
	 */
	private int publishRetryIntervalSecs = 10;
	/**
	 * ssl 配置
	 */
	private Ssl ssl = new Ssl();
	/**
	 * 线程池关闭等待超时时间（秒），默认 6000s（约 100 分钟，沿用 mica-net 默认值）。
	 * 该值仅控制 awaitTermination 的阻塞时长，超时不会强制中断线程；超时后仍在运行的任务会继续执行直到自然结束。
	 */
	private int shutdownTimeoutSec = TioConfig.DEFAULT_SHUTDOWN_TIMEOUT_SEC;

	@Getter
	@Setter
	public static class WillMessage {
		/**
		 * 遗嘱消息 topic
		 */
		private String topic;
		/**
		 * 遗嘱消息 qos，默认： qos0
		 */
		private MqttQoS qos = MqttQoS.QOS0;
		/**
		 * 遗嘱消息 payload
		 */
		private String message;
		/**
		 * 遗嘱消息保留标识符，默认: false
		 */
		private boolean retain = false;
	}

	@Getter
	@Setter
	public static class Ssl {
		/**
		 * 启用 ssl
		 */
		private boolean enabled = false;
		/**
		 * keystore 证书路径
		 */
		private String keystorePath;
		/**
		 * keystore 密码
		 */
		private String keystorePass;
		/**
		 * truststore 证书路径
		 */
		private String truststorePath;
		/**
		 * truststore 密码
		 */
		private String truststorePass;
		/**
		 * 启用的 TLS 协议，为空时使用 JDK 默认配置
		 */
		private String[] protocols;
		/**
		 * 启用的密码套件，为空时使用 JDK 默认配置
		 */
		private String[] cipherSuites;
		/**
		 * 端点识别算法，生产环境建议配置为 HTTPS
		 */
		private String endpointIdentificationAlgorithm;
		/**
		 * TLS 握手时使用的 SNI 域名。必须是完整域名（如 api.example.com），不能是 IP 地址，也不能包含端口号
		 */
		private String serverName;
	}

}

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

import net.dreamlu.mica.net.client.ReconnConf;
import net.dreamlu.mica.net.client.TioClient;
import net.dreamlu.mica.net.client.TioClientConfig;
import net.dreamlu.mica.net.client.intf.TioClientHandler;
import net.dreamlu.mica.net.client.task.HeartbeatTimeoutStrategy;
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.ssl.SslConfig;
import net.dreamlu.mica.net.core.task.HeartbeatMode;
import net.dreamlu.mica.net.utils.hutool.NetUtil;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import net.dreamlu.mica.net.utils.thread.ThreadUtils;
import net.dreamlu.mica.net.utils.thread.pool.SynThreadPoolExecutor;
import net.dreamlu.mica.net.utils.timer.DefaultTimerTaskService;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttConstant;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.dromara.mica.mqtt.codec.codes.MqttConnectReasonCode;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.core.common.RetryProcessor;
import org.dromara.mica.mqtt.core.serializer.MqttJsonSerializer;
import org.dromara.mica.mqtt.core.serializer.MqttSerializer;

import java.io.InputStream;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * mqtt 客户端构造器
 *
 * @author L.cm
 * @author ChangJin Wei (魏昌进)
 */
public final class MqttClientCreator {
	/**
	 * 默认的心跳超时
	 */
	public static final int DEFAULT_KEEP_ALIVE_SECS = 60;
	/**
	 * 等待 MQTT CONNACK 的默认超时时间（秒）
	 */
	public static final int DEFAULT_CONN_ACK_TIMEOUT = 10;
	/**
	 * 名称
	 */
	private String name = "Mica-Mqtt-Client";
	/**
	 * ip，可为空，默认为 127.0.0.1
	 */
	private String ip = "127.0.0.1";
	/**
	 * 端口，默认：1883
	 */
	private int port = 1883;
	/**
	 * TCP 连接超时时间（秒），可为 null，默认：5 秒。仅同步连接（connectSync）生效，异步连接由操作系统控制
	 */
	private Integer timeout;
	/**
	 * 等待 MQTT CONNACK 的超时时间（秒），默认：10 秒。
	 * <p>
	 * TCP 连接建立后，客户端发送 CONNECT 并等待 broker 返回 CONNACK，超过该时间仍未收到则关闭连接并触发重连。
	 * 建议取值小于 keepAliveSecs 的一半，避免心跳包早于 CONNACK 发出。
	 * 小于等于 0 表示不等待，握手卡死时不会主动断开连接。
	 */
	private Integer connAckTimeout = DEFAULT_CONN_ACK_TIMEOUT;
	/**
	 * 绑定 ip，绑定网卡，用于多网卡，默认为 null
	 */
	private String bindIp;
	/**
	 * 绑定端口，默认为 null，采用随机端口
	 */
	private Integer bindPort;
	/**
	 * 接收数据的 buffer size，默认：8k
	 */
	private int readBufferSize = MqttConstant.DEFAULT_MAX_READ_BUFFER_SIZE;
	/**
	 * 消息解析最大 bytes 长度，默认：8092
	 */
	private int maxBytesInMessage = MqttConstant.DEFAULT_MAX_BYTES_IN_MESSAGE;
	/**
	 * mqtt 3.1 会校验此参数为 23，为了减少问题设置成了 64
	 */
	private int maxClientIdLength = MqttConstant.DEFAULT_MAX_CLIENT_ID_LENGTH;
	/**
	 * Keep Alive (s)，如果用户不希望框架层面做心跳相关工作，请把此值设为0或负数
	 */
	private int keepAliveSecs = DEFAULT_KEEP_ALIVE_SECS;
	/**
	 * 心跳检测模式，默认：最后请求时间
	 */
	private HeartbeatMode heartbeatMode = HeartbeatMode.LAST_REQ;
	/**
	 * 心跳超时策略，默认：发送 ping
	 */
	private HeartbeatTimeoutStrategy heartbeatTimeoutStrategy = HeartbeatTimeoutStrategy.PING;
	/**
	 * SSL配置
	 */
	private SslConfig sslConfig;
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
	 * 客户端 id，默认：随机生成
	 */
	private String clientId;
	/**
	 * mqtt 协议，默认：MQTT_5
	 */
	private MqttVersion version = MqttVersion.MQTT_5;
	/**
	 * 用户名
	 */
	private String username = null;
	/**
	 * 密码
	 */
	private String password = null;
	/**
	 * 清除会话
	 * <p>
	 * false 表示如果订阅的客户机断线了，那么要保存其要推送的消息，如果其重新连接时，则将这些消息推送。
	 * true 表示消除，表示客户机是第一次连接，消息所以以前的连接信息。
	 * </p>
	 */
	private boolean cleanStart = true;
	/**
	 * mqtt 5.0 session 有效期，单位秒
	 */
	private Integer sessionExpiryIntervalSecs;
	/**
	 * 遗嘱消息
	 */
	private MqttWillMessage willMessage;
	/**
	 * mqtt5 properties
	 */
	private MqttProperties properties;
	/**
	 * MQTT 5 Topic Alias 状态。由客户端发送路径和 CONNACK 处理器共享。
	 */
	private MqttTopicAliasManager topicAliasManager = new MqttTopicAliasManager();
	/**
	 * 当前连接的服务端是否支持 Subscription Identifier。
	 * CONNACK 未携带该属性时，MQTT 5.0 规范默认支持。
	 */
	private volatile boolean subscriptionIdentifiersAvailable = true;
	/**
	 * 连接监听器
	 */
	private IMqttClientConnectListener connectListener;
	/**
	 * 全局订阅
	 */
	private Set<MqttTopicSubscription> globalSubscribe;
	/**
	 * 全局消息监听器
	 */
	private IMqttClientGlobalMessageListener globalMessageListener;
	/**
	 * 客户端 session
	 */
	private IMqttClientSession clientSession;
	/**
	 * 是否开启监控，默认：false 不开启，节省内存
	 */
	private boolean statEnable = false;
	/**
	 * debug
	 */
	private boolean debug = false;
	/**
	 * tioExecutor
	 */
	private SynThreadPoolExecutor tioExecutor;
	/**
	 * groupExecutor
	 */
	private ExecutorService groupExecutor;
	/**
	 * mqttExecutor
	 */
	private ExecutorService mqttExecutor;
	/**
	 * taskService
	 */
	private TimerTaskService taskService;
	/**
	 * taskService 是否为 creator 自建（build 时默认创建）。
	 * 自建实例由客户端负责启动与停止；外部传入的共享实例生命周期不由客户端管理。
	 */
	private boolean taskServiceOwned;
	/**
	 * TioConfig 自定义配置
	 */
	private Consumer<TioConfig> tioConfigCustomize;
	/**
	 * 序列化
	 */
	private MqttSerializer mqttSerializer;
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
	 * QoS1/2 消息重传次数上限（首次发送之后最多再重传几次），{@code <= 0} 表示不重传，默认：5
	 * <p>
	 * 重传次数耗尽不代表消息被丢弃：消息仍保留在客户端 session 中，重连时会补发。
	 */
	private int publishRetryCount = RetryProcessor.DEFAULT_PUBLISH_RETRY_COUNT;
	/**
	 * QoS1/2 消息重传间隔（秒），默认：10
	 */
	private int publishRetryIntervalSecs = RetryProcessor.DEFAULT_PUBLISH_RETRY_INTERVAL_SECS;
	/**
	 * 线程池关闭等待超时时间（秒），默认 {@link TioConfig#DEFAULT_SHUTDOWN_TIMEOUT_SEC}。
	 * <p>
	 * 客户端最多只持有一个连接，disconnect 处理通常毫秒级完成，默认值已经足够。
	 * 关闭时先 shutdown() 再 awaitTermination，超时即返回失败，不会调用 shutdownNow() 强制中断。
	 */
	private int shutdownTimeoutSec = TioConfig.DEFAULT_SHUTDOWN_TIMEOUT_SEC;

	public String getName() {
		return name;
	}

	public String getIp() {
		return ip;
	}

	public int getPort() {
		return port;
	}

	public Integer getTimeout() {
		return timeout;
	}

	public Integer getConnAckTimeout() {
		return connAckTimeout;
	}

	public String getBindIp() {
		return bindIp;
	}

	public Integer getBindPort() {
		return bindPort;
	}

	public int getReadBufferSize() {
		return readBufferSize;
	}

	public int getMaxBytesInMessage() {
		return maxBytesInMessage;
	}

	public int getMaxClientIdLength() {
		return maxClientIdLength;
	}

	public int getKeepAliveSecs() {
		return keepAliveSecs;
	}

	public HeartbeatMode getHeartbeatMode() {
		return heartbeatMode;
	}

	public HeartbeatTimeoutStrategy getHeartbeatTimeoutStrategy() {
		return heartbeatTimeoutStrategy;
	}

	public SslConfig getSslConfig() {
		return sslConfig;
	}

	public boolean isReconnect() {
		return reconnect;
	}

	public int getRetryCount() {
		return retryCount;
	}

	public long getReInterval() {
		return reInterval;
	}

	public int getReSubscribeBatchSize() {
		return reSubscribeBatchSize;
	}

	public String getClientId() {
		return clientId;
	}

	public MqttVersion getVersion() {
		return version;
	}

	public String getUsername() {
		return username;
	}

	public String getPassword() {
		return password;
	}

	public boolean isCleanStart() {
		return cleanStart;
	}

	public Integer getSessionExpiryIntervalSecs() {
		return sessionExpiryIntervalSecs;
	}

	public MqttWillMessage getWillMessage() {
		return willMessage;
	}

	public MqttProperties getProperties() {
		return properties;
	}

	MqttTopicAliasManager getTopicAliasManager() {
		return topicAliasManager;
	}

	void setTopicAliasManager(MqttTopicAliasManager topicAliasManager) {
		this.topicAliasManager = Objects.requireNonNull(topicAliasManager, "topicAliasManager is null");
	}

	boolean isSubscriptionIdentifiersAvailable() {
		return subscriptionIdentifiersAvailable;
	}

	void setSubscriptionIdentifiersAvailable(boolean subscriptionIdentifiersAvailable) {
		this.subscriptionIdentifiersAvailable = subscriptionIdentifiersAvailable;
	}

	public IMqttClientConnectListener getConnectListener() {
		return connectListener;
	}

	public Set<MqttTopicSubscription> getGlobalSubscribe() {
		return globalSubscribe;
	}

	public IMqttClientGlobalMessageListener getGlobalMessageListener() {
		return globalMessageListener;
	}

	public IMqttClientSession getClientSession() {
		return clientSession;
	}

	public boolean isStatEnable() {
		return statEnable;
	}

	public boolean isDebug() {
		return debug;
	}

	public SynThreadPoolExecutor getTioExecutor() {
		return tioExecutor;
	}

	public ExecutorService getGroupExecutor() {
		return groupExecutor;
	}

	public ExecutorService getMqttExecutor() {
		return mqttExecutor;
	}

	public TimerTaskService getTaskService() {
		return taskService;
	}

	public boolean isTaskServiceOwned() {
		return taskServiceOwned;
	}

	public MqttSerializer getMqttSerializer() {
		return mqttSerializer;
	}

	public boolean isDisconnectBeforeStop() {
		return disconnectBeforeStop;
	}

	public boolean isPendingPublishQueueEnabled() {
		return pendingPublishQueueEnabled;
	}

	public int getPendingPublishQueueSize() {
		return pendingPublishQueueSize;
	}

	public int getPublishRetryCount() {
		return publishRetryCount;
	}

	public int getPublishRetryIntervalSecs() {
		return publishRetryIntervalSecs;
	}

	/**
	 * 设置 QoS1/2 消息重传次数上限。
	 *
	 * @param publishRetryCount 重传次数上限，{@code <= 0} 表示不重传
	 * @return this
	 */
	public MqttClientCreator publishRetryCount(int publishRetryCount) {
		this.publishRetryCount = publishRetryCount;
		return this;
	}

	/**
	 * 设置 QoS1/2 消息重传间隔。
	 *
	 * @param publishRetryIntervalSecs 重传间隔（秒）
	 * @return this
	 */
	public MqttClientCreator publishRetryIntervalSecs(int publishRetryIntervalSecs) {
		this.publishRetryIntervalSecs = publishRetryIntervalSecs;
		return this;
	}

	public MqttClientCreator name(String name) {
		this.name = name;
		return this;
	}

	public MqttClientCreator ip(String ip) {
		this.ip = ip;
		return this;
	}

	public MqttClientCreator port(int port) {
		this.port = port;
		return this;
	}

	public MqttClientCreator timeout(Integer timeout) {
		this.timeout = timeout;
		return this;
	}

	/**
	 * 设置等待 MQTT CONNACK 的超时时间（秒）
	 *
	 * @param connAckTimeout 超时时间，小于等于 0 表示不等待
	 * @return this
	 */
	public MqttClientCreator connAckTimeout(Integer connAckTimeout) {
		this.connAckTimeout = connAckTimeout;
		return this;
	}

	public MqttClientCreator bindIp(String bindIp) {
		this.bindIp = bindIp;
		return this;
	}

	public MqttClientCreator bindPort(Integer bindPort) {
		this.bindPort = bindPort;
		return this;
	}

	public MqttClientCreator bindNetworkInterface(String networkInterfaceName) {
		if (StrUtil.isBlank(networkInterfaceName)) {
			return this;
		} else {
			String ipV4 = NetUtil.getNetworkInterfaceIpV4(networkInterfaceName);
			return bindIp(Objects.requireNonNull(ipV4, "获取网卡 ip 为 null"));
		}
	}

	public MqttClientCreator readBufferSize(int readBufferSize) {
		this.readBufferSize = readBufferSize;
		return this;
	}

	public MqttClientCreator maxBytesInMessage(int maxBytesInMessage) {
		this.maxBytesInMessage = maxBytesInMessage;
		return this;
	}

	public MqttClientCreator maxClientIdLength(int maxClientIdLength) {
		this.maxClientIdLength = maxClientIdLength;
		return this;
	}

	public MqttClientCreator keepAliveSecs(int keepAliveSecs) {
		this.keepAliveSecs = keepAliveSecs;
		return this;
	}

	public MqttClientCreator heartbeatMode(HeartbeatMode heartbeatMode) {
		this.heartbeatMode = heartbeatMode;
		return this;
	}

	public MqttClientCreator heartbeatTimeoutStrategy(HeartbeatTimeoutStrategy heartbeatTimeoutStrategy) {
		this.heartbeatTimeoutStrategy = heartbeatTimeoutStrategy;
		return this;
	}

	public MqttClientCreator useSsl() {
		return sslConfig(SslConfig.forClient());
	}

	public MqttClientCreator useSsl(String trustStoreFile, String trustPassword) {
		return sslConfig(SslConfig.forClient(trustStoreFile, trustPassword));
	}

	public MqttClientCreator useSsl(String keyStoreFile, String keyPasswd, String trustStoreFile, String trustPassword) {
		return sslConfig(SslConfig.forClient(keyStoreFile, keyPasswd, trustStoreFile, trustPassword));
	}

	public MqttClientCreator useSsl(InputStream trustStoreInputStream, String trustPassword) {
		return sslConfig(SslConfig.forClient(trustStoreInputStream, trustPassword));
	}

	public MqttClientCreator useSsl(InputStream keyStoreInputStream, String keyPasswd, InputStream trustStoreInputStream, String trustPassword) {
		return sslConfig(SslConfig.forClient(keyStoreInputStream, keyPasswd, trustStoreInputStream, trustPassword));
	}

	public MqttClientCreator sslConfig(SslConfig sslConfig) {
		this.sslConfig = sslConfig;
		return this;
	}

	public MqttClientCreator reconnect(boolean reconnect) {
		this.reconnect = reconnect;
		return this;
	}

	public MqttClientCreator retryCount(int retryCount) {
		this.retryCount = retryCount;
		return this;
	}

	public MqttClientCreator reInterval(long reInterval) {
		this.reInterval = reInterval;
		return this;
	}

	public MqttClientCreator reSubscribeBatchSize(int reSubscribeBatchSize) {
		this.reSubscribeBatchSize = reSubscribeBatchSize;
		return this;
	}

	public MqttClientCreator clientId(String clientId) {
		this.clientId = clientId;
		return this;
	}

	public MqttClientCreator version(MqttVersion version) {
		this.version = version;
		return this;
	}

	public MqttClientCreator username(String username) {
		this.username = username;
		return this;
	}

	public MqttClientCreator password(String password) {
		this.password = password;
		return this;
	}

	public MqttClientCreator cleanStart(boolean cleanStart) {
		this.cleanStart = cleanStart;
		return this;
	}

	public MqttClientCreator sessionExpiryIntervalSecs(Integer sessionExpiryIntervalSecs) {
		this.sessionExpiryIntervalSecs = sessionExpiryIntervalSecs;
		return this;
	}

	public MqttClientCreator willMessage(MqttWillMessage willMessage) {
		this.willMessage = willMessage;
		return this;
	}

	public MqttClientCreator willMessage(Consumer<MqttWillMessage.Builder> consumer) {
		MqttWillMessage.Builder builder = MqttWillMessage.builder();
		consumer.accept(builder);
		return willMessage(builder.build());
	}

	public MqttClientCreator properties(MqttProperties properties) {
		this.properties = properties;
		return this;
	}

	public MqttClientCreator connectListener(IMqttClientConnectListener connectListener) {
		this.connectListener = connectListener;
		return this;
	}

	public MqttClientCreator globalSubscribe(String... topics) {
		Objects.requireNonNull(topics, "globalSubscribe topics is null.");
		List<MqttTopicSubscription> subscriptionList = Arrays.stream(topics)
			.map(MqttTopicSubscription::new)
			.collect(Collectors.toList());
		return globalSubscribe(subscriptionList);
	}

	public MqttClientCreator globalSubscribe(MqttTopicSubscription... topics) {
		Objects.requireNonNull(topics, "globalSubscribe topics is null.");
		return globalSubscribe(Arrays.asList(topics));
	}

	public MqttClientCreator globalSubscribe(List<MqttTopicSubscription> topicList) {
		Objects.requireNonNull(topicList, "globalSubscribe topicList is null.");
		if (this.globalSubscribe == null) {
			this.globalSubscribe = new HashSet<>(topicList);
		} else {
			this.globalSubscribe.addAll(topicList);
		}
		return this;
	}

	public MqttClientCreator globalMessageListener(IMqttClientGlobalMessageListener globalMessageListener) {
		this.globalMessageListener = globalMessageListener;
		return this;
	}

	public MqttClientCreator clientSession(IMqttClientSession clientSession) {
		this.clientSession = clientSession;
		return this;
	}

	public MqttClientCreator statEnable() {
		return statEnable(true);
	}

	public MqttClientCreator statEnable(boolean enable) {
		this.statEnable = enable;
		return this;
	}

	public MqttClientCreator debug() {
		return debug(true);
	}

	public MqttClientCreator debug(boolean debug) {
		this.debug = debug;
		return this;
	}

	public MqttClientCreator tioExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("tioExecutor poolSize must be greater than zero.");
		}
		return tioExecutor(ThreadUtils.getTioExecutor(poolSize));
	}

	public MqttClientCreator tioExecutor(SynThreadPoolExecutor tioExecutor) {
		this.tioExecutor = tioExecutor;
		return this;
	}

	public MqttClientCreator groupExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("groupExecutor poolSize must be greater than zero.");
		}
		return groupExecutor(ThreadUtils.getGroupExecutor(poolSize));
	}

	public MqttClientCreator groupExecutor(ExecutorService groupExecutor) {
		this.groupExecutor = groupExecutor;
		return this;
	}

	public MqttClientCreator mqttExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("poolSize must be greater than zero.");
		}
		return mqttExecutor(ThreadUtils.getBizExecutor(poolSize));
	}

	public MqttClientCreator mqttExecutor(ExecutorService mqttExecutor) {
		this.mqttExecutor = mqttExecutor;
		return this;
	}

	public MqttClientCreator taskService(TimerTaskService taskService) {
		this.taskService = taskService;
		this.taskServiceOwned = false;
		return this;
	}

	public MqttClientCreator tioConfigCustomize(Consumer<TioConfig> tioConfigCustomize) {
		this.tioConfigCustomize = tioConfigCustomize;
		return this;
	}

	public MqttClientCreator mqttJsonSerializer(MqttSerializer mqttSerializer) {
		this.mqttSerializer = mqttSerializer;
		return this;
	}

	/**
	 * 停止前是否发送 disconnect 消息，默认：true 不会触发遗嘱消息
	 */
	public MqttClientCreator disconnectBeforeStop() {
		return disconnectBeforeStop(true);
	}

	/**
	 * 停止前是否发送 disconnect 消息，默认：true 不会触发遗嘱消息
	 */
	public MqttClientCreator disconnectBeforeStop(boolean disconnectBeforeStop) {
		this.disconnectBeforeStop = disconnectBeforeStop;
		return this;
	}

	/**
	 * 设置开启 MQTT 连接前待发送消息队列
	 *
	 * @return MqttClientCreator
	 */
	public MqttClientCreator pendingPublishQueueEnabled() {
		return pendingPublishQueueEnabled(true);
	}

	/**
	 * 设置是否开启 MQTT 连接前待发送消息队列，默认：false
	 *
	 * @param pendingPublishQueueEnabled 是否开启
	 * @return MqttClientCreator
	 */
	public MqttClientCreator pendingPublishQueueEnabled(boolean pendingPublishQueueEnabled) {
		this.pendingPublishQueueEnabled = pendingPublishQueueEnabled;
		return this;
	}

	/**
	 * 设置 MQTT 连接成功前的发布消息队列大小，默认：10
	 *
	 * @param pendingPublishQueueSize 队列大小
	 * @return MqttClientCreator
	 */
	public MqttClientCreator pendingPublishQueueSize(int pendingPublishQueueSize) {
		this.pendingPublishQueueSize = pendingPublishQueueSize;
		return this;
	}

	public int getShutdownTimeoutSec() {
		return shutdownTimeoutSec;
	}

	/**
	 * 设置线程池关闭等待超时时间（秒），默认 {@link TioConfig#DEFAULT_SHUTDOWN_TIMEOUT_SEC}。
	 * 注意：该值仅控制 awaitTermination 的阻塞时长，超时不会强制中断线程；
	 * 超时后仍在运行的任务会继续执行直到自然结束。
	 *
	 * @param shutdownTimeoutSec 关闭超时（秒），必须大于 0
	 * @return MqttClientCreator
	 */
	public MqttClientCreator shutdownTimeoutSec(int shutdownTimeoutSec) {
		if (shutdownTimeoutSec <= 0) {
			throw new IllegalArgumentException("shutdownTimeoutSec must be greater than 0");
		}
		this.shutdownTimeoutSec = shutdownTimeoutSec;
		return this;
	}

	/**
	 * 构建一个新的 MqttClientCreator
	 *
	 * @return 新的 MqttClientCreator
	 */
	public MqttClientCreator newCreator() {
		return new MqttClientCreator()
			.name(this.name)
			.ip(this.ip)
			.port(this.port)
			.timeout(this.timeout)
			.connAckTimeout(this.connAckTimeout)
			.bindIp(this.bindIp)
			.readBufferSize(this.readBufferSize)
			.maxBytesInMessage(this.maxBytesInMessage)
			.maxClientIdLength(this.maxClientIdLength)
			.keepAliveSecs(this.keepAliveSecs)
			.sslConfig(this.sslConfig)
			.reconnect(this.reconnect)
			.reInterval(this.reInterval)
			.retryCount(this.retryCount)
			.reSubscribeBatchSize(this.reSubscribeBatchSize)
			.version(this.version)
			.cleanStart(this.cleanStart)
			.sessionExpiryIntervalSecs(this.sessionExpiryIntervalSecs)
			.willMessage(this.willMessage)
			.connectListener(this.connectListener)
			.statEnable(this.statEnable)
			.debug(this.debug)
			.mqttJsonSerializer(this.mqttSerializer)
			.disconnectBeforeStop(this.disconnectBeforeStop)
			.pendingPublishQueueEnabled(this.pendingPublishQueueEnabled)
			.pendingPublishQueueSize(this.pendingPublishQueueSize)
			.publishRetryCount(this.publishRetryCount)
			.publishRetryIntervalSecs(this.publishRetryIntervalSecs);
	}

	/**
	 * 生成默认的 clientId
	 *
	 * @return clientId
	 */
	private static String generateClientId() {
		// 默认为：MICA-MQTT- 前缀和 36进制的纳秒数
		return "MICA-MQTT-" + Long.toString(System.nanoTime(), 36);
	}

	private MqttClient build() {
		// 1. clientId 为空，生成默认的 clientId
		if (StrUtil.isBlank(this.clientId)) {
			this.clientId = generateClientId();
		}
		// 2. 客户端 session
		if (this.clientSession == null) {
			this.clientSession = new DefaultMqttClientSession();
		}
		// 初始化待发送消息队列
		if (this.pendingPublishQueueEnabled) {
			this.clientSession.initPendingPublishQueue(this.pendingPublishQueueSize);
		}
		// tioExecutor
		if (this.tioExecutor == null) {
			this.tioExecutor = ThreadUtils.getTioExecutor(3);
		}
		// groupExecutor
		if (this.groupExecutor == null) {
			this.groupExecutor = ThreadUtils.getGroupExecutor(4);
		}
		// mqttExecutor
		if (this.mqttExecutor == null) {
			this.mqttExecutor = ThreadUtils.getBizExecutor(Math.max(2, ThreadUtils.CORE_POOL_SIZE));
		}
		// taskService
		if (this.taskService == null) {
			this.taskService = new DefaultTimerTaskService();
			this.taskServiceOwned = true;
		}
		// heartbeatMode
		if (this.heartbeatMode == null) {
			this.heartbeatMode = HeartbeatMode.LAST_REQ;
		}
		if (this.mqttSerializer == null) {
			this.mqttSerializer = new MqttJsonSerializer();
		}
		IMqttClientProcessor processor = new DefaultMqttClientProcessor(this);
		// 4. 初始化 mqtt 处理器
		TioClientHandler clientAioHandler = new MqttClientAioHandler(this, processor);
		MqttClientAioListener clientAioListener = new MqttClientAioListener(this);
		// 5. TCP 已连接时等待 CONNACK，由握手超时关闭连接后再重连，避免重复替换 Socket。
		ReconnConf reconnConf = null;
		if (this.reconnect) {
			reconnConf = new ReconnConf(this.reInterval, this.retryCount);
		}
		// 6. tioConfig
		TioClientConfig clientConfig = new TioClientConfig(clientAioHandler, clientAioListener, reconnConf, tioExecutor, groupExecutor);
		clientConfig.setName(this.name);
		clientConfig.setShutdownTimeoutSec(this.shutdownTimeoutSec);
		// 7. 心跳超时时间
		clientConfig.setHeartbeatTimeout(TimeUnit.SECONDS.toMillis(this.keepAliveSecs));
		// 设置心跳检测模式为 LAST_REQ，keepAliveSecs 周期内，最后发送的时间差
		clientConfig.setHeartbeatMode(this.heartbeatMode);
		clientConfig.setHeartbeatTimeoutStrategy(this.heartbeatTimeoutStrategy);
		// 8. mqtt 消息最大长度，小于 1 则使用默认的，可通过 property tio.default.read.buffer.size 设置默认大小
		if (this.readBufferSize > 0) {
			clientConfig.setReadBufferSize(this.readBufferSize);
		}
		// 9. ssl 证书设置
		if (this.sslConfig != null) {
			clientConfig.setSslConfig(this.sslConfig);
		}
		// 10. 是否开启监控
		clientConfig.statOn = this.statEnable;
		if (this.debug) {
			clientConfig.debug = true;
		}
		// 11. 绑定 clientId 到 context 上，可以 context.getId() 获取
		clientConfig.setTioUuid(new MqttClientId(this));
		// 12. 自定义处理
		if (this.tioConfigCustomize != null) {
			this.tioConfigCustomize.accept(clientConfig);
		}
		// 13. tioClient
		try {
			TioClient tioClient = new TioClient(clientConfig);
			clientAioListener.setTioClient(tioClient);
			MqttClient mqttClient = new MqttClient(tioClient, this);
			clientAioListener.setMqttClient(mqttClient);
			return mqttClient;
		} catch (Exception e) {
			throw new IllegalStateException("Mica mqtt client start fail.", e);
		}
	}

	/**
	 * 默认异步连接
	 *
	 * @return TioClient
	 */
	public MqttClient connect() {
		return this.build().start(false);
	}

	/**
	 * 同步连接
	 *
	 * @return TioClient
	 */
	public MqttClient connectSync() {
		return this.build().start(true);
	}

	/**
	 * 连接测试
	 *
	 * @return MqttConnectReasonCode
	 */
	public MqttConnectReasonCode connectTest() {
		return connectTest(3, TimeUnit.SECONDS);
	}

	/**
	 * 连接测试
	 *
	 * @param timeout  timeout
	 * @param timeUnit TimeUnit
	 * @return MqttConnectReasonCode
	 */
	public MqttConnectReasonCode connectTest(long timeout, TimeUnit timeUnit) {
		// 1. clientId 为空，生成默认的 clientId
		if (StrUtil.isBlank(this.clientId)) {
			this.clientId = generateClientId();
		}
		CompletableFuture<MqttConnectReasonCode> future = new CompletableFuture<>();
		IMqttClientProcessor processor = new MqttClientConnectTestProcessor(future);
		// 2. 初始化 mqtt 处理器
		TioClientHandler clientAioHandler = new MqttClientAioHandler(this, processor);
		// connectTest 自带等待期限（timeout 参数），不启用 CONNACK 握手超时，
		// 避免握手超时先于调用方的期限触发，把真实原因码掩盖成「服务器不可用」
		MqttClientAioListener clientAioListener = new MqttClientAioListener(this, false);
		// 3. tioConfig
		TioClientConfig tioConfig = new TioClientConfig(clientAioHandler, clientAioListener);
		tioConfig.setName(this.name);
		// 4. 心跳超时时间，关闭心跳检测
		tioConfig.setHeartbeatTimeout(0);
		TioClient tioClient;
		try {
			tioClient = new TioClient(tioConfig);
			clientAioListener.setTioClient(tioClient);
			tioClient.asyncConnect(new Node(this.getIp(), this.getPort()), this.bindIp, this.bindPort, this.timeout);
		} catch (Exception e) {
			throw new IllegalStateException("Mica mqtt client start fail.", e);
		}
		try {
			return future.get(timeout, timeUnit);
		} catch (Exception e) {
			// 超时，一般为服务器不可用
			return MqttConnectReasonCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE;
		} finally {
			tioClient.stop();
		}
	}

}

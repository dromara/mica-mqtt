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

import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.task.HeartbeatMode;
import net.dreamlu.mica.net.server.TioServerConfig;
import net.dreamlu.mica.net.server.intf.TioServerHandler;
import net.dreamlu.mica.net.server.intf.TioServerListener;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import net.dreamlu.mica.net.utils.json.JsonAdapter;
import net.dreamlu.mica.net.utils.json.JsonUtil;
import net.dreamlu.mica.net.utils.thread.ThreadUtils;
import net.dreamlu.mica.net.utils.thread.pool.SynThreadPoolExecutor;
import net.dreamlu.mica.net.utils.timer.DefaultTimerTaskService;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.codec.MqttConstant;
import org.dromara.mica.mqtt.core.common.RetryProcessor;
import org.dromara.mica.mqtt.core.serializer.MqttJsonSerializer;
import org.dromara.mica.mqtt.core.serializer.MqttSerializer;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerAuthHandler;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerExtendedAuthHandler;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerPublishPermission;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerSubscribeValidator;
import org.dromara.mica.mqtt.core.server.auth.IMqttServerUniqueIdService;
import org.dromara.mica.mqtt.core.server.event.IMqttConnectStatusListener;
import org.dromara.mica.mqtt.core.server.event.IMqttMessageListener;
import org.dromara.mica.mqtt.core.server.event.IMqttSessionListener;
import org.dromara.mica.mqtt.core.server.interceptor.IMqttMessageInterceptor;
import org.dromara.mica.mqtt.core.server.listener.IMqttProtocolListener;
import org.dromara.mica.mqtt.core.server.listener.MqttHttpApiListener;
import org.dromara.mica.mqtt.core.server.listener.MqttProtocolListener;
import org.dromara.mica.mqtt.core.server.listener.MqttProtocolListeners;
import org.dromara.mica.mqtt.core.server.pipeline.*;
import org.dromara.mica.mqtt.core.server.pipeline.handler.MessageListenerHandler;
import org.dromara.mica.mqtt.core.server.pipeline.handler.RetainMessageHandler;
import org.dromara.mica.mqtt.core.server.pipeline.handler.SubscriptionForwardHandler;
import org.dromara.mica.mqtt.core.server.pipeline.message.*;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.InMemoryMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.SessionExpireScheduler;
import org.dromara.mica.mqtt.core.server.store.IMqttMessageStore;
import org.dromara.mica.mqtt.core.server.store.InMemoryMqttMessageStore;
import org.dromara.mica.mqtt.core.server.will.WillDelayScheduler;
import org.dromara.mica.mqtt.core.server.support.DefaultMqttConnectStatusListener;
import org.dromara.mica.mqtt.core.server.support.DefaultMqttServerAuthHandler;
import org.dromara.mica.mqtt.core.server.support.DefaultMqttServerProcessor;
import org.dromara.mica.mqtt.core.server.support.DefaultMqttServerUniqueIdServiceImpl;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * mqtt 服务端参数构造
 *
 * @author L.cm
 * @author ChangJin Wei (魏昌进)
 */
public class MqttServerCreator {

	/**
	 * 名称
	 */
	private String name = "Mica-Mqtt-Server";
	/**
	 * 监听器
	 */
	private final List<IMqttProtocolListener> listeners = new ArrayList<>();
	/**
	 * 关闭钩子，在 {@link MqttServer#stop()} 最开始依次执行。
	 * <p>
	 * 供上层扩展（如 broker 的规则引擎）释放自己装配的资源，避免侵入 server 生命周期。
	 * </p>
	 */
	private final List<Runnable> shutdownHooks = new ArrayList<>();
	/**
	 * 心跳超时时间(单位: 毫秒 默认: 1000 * 120)，如果用户不希望框架层面做心跳相关工作，请把此值设为0或负数
	 */
	private Long heartbeatTimeout;
	/**
	 * MQTT 客户端 keepalive 系数，连接超时缺省为连接设置的 keepalive * keepaliveBackoff * 2，默认：0.75
	 * <p>
	 * 如果读者想对该值做一些调整，可以在此进行配置。比如设置为 0.75，则变为 keepalive * 1.5。但是该值不得小于 0.5，否则将小于 keepalive 设定的时间。
	 */
	private float keepaliveBackoff = 0.75F;
	/**
	 * 接收数据的 buffer size，默认：8k
	 */
	private int readBufferSize = MqttConstant.DEFAULT_MAX_READ_BUFFER_SIZE;
	/**
	 * 消息解析最大 bytes 长度，默认：10M
	 */
	private int maxBytesInMessage = MqttConstant.DEFAULT_MAX_BYTES_IN_MESSAGE;
	/**
	 * 认证处理器
	 */
	private IMqttServerAuthHandler authHandler;
	/**
	 * MQTT 5.0 扩展认证 handler（P2.7）。
	 * <p>
	 * 可选；未配置时收到 AUTH 报文忽略。配置后启用 PR8 行为。
	 */
	private IMqttServerExtendedAuthHandler extendedAuthHandler;
	/**
	 * 唯一 id 服务
	 */
	private IMqttServerUniqueIdService uniqueIdService;
	/**
	 * 订阅校验器
	 */
	private IMqttServerSubscribeValidator subscribeValidator;
	/**
	 * 发布权限校验
	 */
	private IMqttServerPublishPermission publishPermission;
	/**
	 * 消息处理器
	 */
	private final IMqttMessagePipeline messagePipeline = new DefaultMqttMessagePipeline();;
	/**
	 * 发布消息管线处理器
	 */
	private final IMqttPublishPipeline publishPipeline = new DefaultMqttPublishPipeline();
	/**
	 * 消息存储
	 */
	private IMqttMessageStore messageStore;
	/**
	 * Will Delay Interval 调度器（MQTT 5.0 spec 3.1.3.5）
	 */
	private WillDelayScheduler willDelayScheduler;
	/**
	 * PR9（P2.8）Session Expiry Interval 调度器。
	 */
	private SessionExpireScheduler sessionExpireScheduler;
	/**
	 * session 管理
	 */
	private IMqttSessionManager sessionManager;
	/**
	 * 是否启用持久会话（cleanSession=false / MQTT5 Clean Start=false 的会话跨连接保留）
	 */
	private boolean enablePersistentSession = true;
	/**
	 * 每个会话的离线消息队列上限，&lt;= 0 表示不缓存离线消息
	 */
	private int maxOfflineQueueSize = 1000;
	/**
	 * 离线消息保存时长（秒），0 表示不限期
	 */
	private long offlineMessageTtlSeconds = 0L;
	/**
	 * QoS0 消息是否也进入离线队列
	 */
	private boolean mqueueStoreQos0 = false;
	/**
	 * MQTT5 客户端未携带 Session Expiry Interval 属性时的默认会话过期时间（秒）
	 * <p>
	 * spec 3.1.2.11.2：客户端未声明时按 0 处理，即网络连接关闭后会话即结束；
	 * 这里保留配置项，需要"服务端兜底默认时长"的场景可以显式设置。
	 */
	private long sessionExpiryIntervalSeconds = 0L;
	/**
	 * MQTT3.1.1 持久会话空闲过期时间（秒），0 表示不自动过期
	 */
	private long v311IdleSessionTimeoutSeconds = 0L;
	/**
	 * 每会话在途消息上限，&lt;= 0 表示不限制
	 */
	private int maxInflightPerSession = 1000;
	/**
	 * QoS1/2 消息重传次数上限（首次发送之后最多再重传几次），&lt;= 0 表示不重传，默认：5
	 * <p>
	 * 重传次数耗尽不代表消息被丢弃：在途消息仍保留在会话里，客户端重连时会补发。
	 */
	private int publishRetryCount = RetryProcessor.DEFAULT_PUBLISH_RETRY_COUNT;
	/**
	 * QoS1/2 消息重传间隔（秒），默认：10
	 */
	private int publishRetryIntervalSecs = RetryProcessor.DEFAULT_PUBLISH_RETRY_INTERVAL_SECS;
	/**
	 * 每客户端在线积压（待发送队列）上限，&lt;= 0 表示不限制
	 * <p>
	 * 客户端 Receive Maximum 满额后，后续 QoS&gt;0 的 PUBLISH 会进入待发送队列；
	 * 队列达到上限后新的投递被明确拒绝（返回 false 并打日志），避免慢接收端把服务端内存撑爆。
	 */
	private int maxPublishBacklogSize = 1000;
	/**
	 * session 监听
	 */
	private IMqttSessionListener sessionListener;
	/**
	 * 消息监听
	 */
	private IMqttMessageListener messageListener;
	/**
	 * 连接状态监听
	 */
	private IMqttConnectStatusListener connectStatusListener;
	/**
	 * debug
	 */
	private boolean debug = false;
	/**
	 * mqtt 3.1 会校验此参数为 23，为了减少问题设置成了 64
	 */
	private int maxClientIdLength = MqttConstant.DEFAULT_MAX_CLIENT_ID_LENGTH;
	/**
	 * 节点名称，用于处理集群
	 */
	private String nodeName;
	/**
	 * 是否用队列发送
	 */
	private boolean useQueueSend = true;
	/**
	 * 是否用队列解码（系统初始化时确定该值，中途不要变更此值，否则在切换的时候可能导致消息丢失）
	 */
	private boolean useQueueDecode = false;
	/**
	 * 是否开启监控，不开启可节省内存，默认：true
	 */
	private boolean statEnable = true;
	/**
	 * TioConfig 自定义配置
	 */
	private Consumer<TioServerConfig> tioConfigCustomize;
	/**
	 * 消息拦截器
	 */
	private final MqttMessageInterceptors messageInterceptors = new MqttMessageInterceptors();
	/**
	 * tioExecutor
	 */
	private SynThreadPoolExecutor tioExecutor;
	/**
	 * groupExecutor
	 */
	private ExecutorService groupExecutor;
	/**
	 * 业务消费线程
	 */
	private ExecutorService mqttExecutor;
	/**
	 * taskService
	 */
	private TimerTaskService taskService;
	/**
	 * taskService 是否由本服务端创建：自建实例在 stop 时关闭，
	 * 外部传入的共享时间轮由调用方管理，单个服务端不能关闭它。
	 */
	private boolean taskServiceOwned = true;
	/**
	 * json 处理器
	 */
	private JsonAdapter jsonAdapter;
	/**
	 * 开启代理协议支持
	 */
	private boolean proxyProtocolOn = false;

	private MqttSerializer mqttSerializer;
	/**
	 * mqtt 5.0 服务端能力配置，用于在 CONNACK 中告知客户端
	 */
	private final MqttServerProperties properties = new MqttServerProperties();
	/**
	 * 线程池关闭等待超时时间（秒），默认 {@link TioConfig#DEFAULT_SHUTDOWN_TIMEOUT_SEC}。
	 * <p>
	 * 服务端 stop 时会按连接逐个触发 {@link org.dromara.mica.mqtt.core.server.event.IMqttConnectStatusListener#onDisconnect}，
	 * 这些任务由 groupExecutor（默认 8~16 线程）串行处理。关闭时先 shutdown() 再 awaitTermination，
	 * 超时即返回失败，不会调用 shutdownNow() 强制中断；仍在运行的任务会自然执行直到结束。
	 * 如设备量较大或 onDisconnect 较耗时，请同步调大此值，并把部署环境的终止宽限期
	 * （如 k8s terminationGracePeriodSeconds）调到不小于此值。
	 */
	private int shutdownTimeoutSec = TioConfig.DEFAULT_SHUTDOWN_TIMEOUT_SEC;

	public String getName() {
		return name;
	}

	public MqttServerCreator name(String name) {
		this.name = name;
		return this;
	}


	public Long getHeartbeatTimeout() {
		return heartbeatTimeout;
	}

	public MqttServerCreator heartbeatTimeout(Long heartbeatTimeout) {
		this.heartbeatTimeout = heartbeatTimeout;
		return this;
	}

	public float getKeepaliveBackoff() {
		return keepaliveBackoff;
	}

	public MqttServerCreator keepaliveBackoff(float keepaliveBackoff) {
		if (keepaliveBackoff <= 0.5) {
			throw new IllegalArgumentException("keepalive backoff must greater than 0.5");
		}
		this.keepaliveBackoff = keepaliveBackoff;
		return this;
	}

	public int getReadBufferSize() {
		return readBufferSize;
	}

	public MqttServerCreator readBufferSize(int readBufferSize) {
		this.readBufferSize = readBufferSize;
		return this;
	}

	public int getMaxBytesInMessage() {
		return maxBytesInMessage;
	}

	public MqttServerCreator maxBytesInMessage(int maxBytesInMessage) {
		if (maxBytesInMessage < 1) {
			throw new IllegalArgumentException("maxBytesInMessage must be greater than 0.");
		}
		this.maxBytesInMessage = maxBytesInMessage;
		return this;
	}

	public IMqttServerAuthHandler getAuthHandler() {
		return authHandler;
	}

	public MqttServerCreator authHandler(IMqttServerAuthHandler authHandler) {
		this.authHandler = authHandler;
		return this;
	}

	public MqttServerCreator usernamePassword(String username, String password) {
		return authHandler(new DefaultMqttServerAuthHandler(username, password));
	}

	public IMqttServerExtendedAuthHandler getExtendedAuthHandler() {
		return extendedAuthHandler;
	}

	public MqttServerCreator extendedAuthHandler(IMqttServerExtendedAuthHandler extendedAuthHandler) {
		this.extendedAuthHandler = extendedAuthHandler;
		return this;
	}

	public IMqttServerUniqueIdService getUniqueIdService() {
		return uniqueIdService;
	}

	public MqttServerCreator uniqueIdService(IMqttServerUniqueIdService uniqueIdService) {
		this.uniqueIdService = uniqueIdService;
		return this;
	}

	public IMqttServerSubscribeValidator getSubscribeValidator() {
		return subscribeValidator;
	}

	public MqttServerCreator subscribeValidator(IMqttServerSubscribeValidator subscribeValidator) {
		this.subscribeValidator = subscribeValidator;
		return this;
	}

	public IMqttServerPublishPermission getPublishPermission() {
		return publishPermission;
	}

	public MqttServerCreator publishPermission(IMqttServerPublishPermission publishPermission) {
		this.publishPermission = publishPermission;
		return this;
	}

	public IMqttMessagePipeline getMessagePipeline() {
		return messagePipeline;
	}

	public MqttServerCreator addMessagePipelineHandler(MqttMessagePipelineHandler handler) {
		this.messagePipeline.addHandler(handler);
		return this;
	}

	public IMqttPublishPipeline getPublishPipeline() {
		return publishPipeline;
	}

	public MqttServerCreator addPublishPipelineHandler(MqttPublishPipelineHandler handler) {
		this.publishPipeline.addHandler(handler);
		return this;
	}

	public IMqttMessageStore getMessageStore() {
		return messageStore;
	}

	/**
	 * 获取消息存储，未显式配置时创建默认的内存实现。
	 * <p>
	 * 这是消息存储的唯一装配入口：集群模式需要在 build 之前拿到同一个实例做包装，
	 * 若各自创建默认实现，默认组就不会被集群复制。
	 * </p>
	 *
	 * @return 消息存储
	 */
	public IMqttMessageStore getOrCreateMessageStore() {
		if (this.messageStore == null) {
			this.messageStore = new InMemoryMqttMessageStore();
		}
		return this.messageStore;
	}

	public MqttServerCreator messageStore(IMqttMessageStore messageStore) {
		this.messageStore = messageStore;
		return this;
	}

	public WillDelayScheduler getWillDelayScheduler() {
		return willDelayScheduler;
	}

	public MqttServerCreator willDelayScheduler(WillDelayScheduler willDelayScheduler) {
		this.willDelayScheduler = willDelayScheduler;
		return this;
	}

	public SessionExpireScheduler getSessionExpireScheduler() {
		return sessionExpireScheduler;
	}

	public MqttServerCreator sessionExpireScheduler(SessionExpireScheduler sessionExpireScheduler) {
		this.sessionExpireScheduler = sessionExpireScheduler;
		return this;
	}

	public IMqttSessionManager getSessionManager() {
		return sessionManager;
	}

	public MqttServerCreator sessionManager(IMqttSessionManager sessionManager) {
		this.sessionManager = sessionManager;
		return this;
	}

	/**
	 * 是否启用持久会话（cleanSession=false / MQTT5 Clean Start=false 的会话跨连接保留），默认 {@code true}。
	 * <p>
	 * 关闭后退化为原行为：连接断开即清理会话，离线消息直接丢弃。
	 */
	public MqttServerCreator enablePersistentSession(boolean enablePersistentSession) {
		this.enablePersistentSession = enablePersistentSession;
		return this;
	}

	/**
	 * 每个会话的离线消息队列上限，&lt;= 0 表示不缓存离线消息，默认 1000。
	 */
	public MqttServerCreator maxOfflineQueueSize(int maxOfflineQueueSize) {
		this.maxOfflineQueueSize = maxOfflineQueueSize;
		return this;
	}

	/**
	 * 离线消息保存时长（秒），0 表示不限期，默认 0。
	 */
	public MqttServerCreator offlineMessageTtlSeconds(long offlineMessageTtlSeconds) {
		this.offlineMessageTtlSeconds = offlineMessageTtlSeconds;
		return this;
	}

	/**
	 * QoS0 消息是否也进入离线队列，默认 {@code false}（QoS0 不保证投递，默认丢弃）。
	 */
	public MqttServerCreator mqueueStoreQos0(boolean mqueueStoreQos0) {
		this.mqueueStoreQos0 = mqueueStoreQos0;
		return this;
	}

	/**
	 * MQTT5 客户端未携带 Session Expiry Interval 属性时的默认会话过期时间（秒），默认 0。
	 * <p>
	 * spec 3.1.2.11.2：客户端未声明时按 0 处理，即连接关闭后会话即结束。
	 */
	public MqttServerCreator sessionExpiryIntervalSeconds(long sessionExpiryIntervalSeconds) {
		this.sessionExpiryIntervalSeconds = sessionExpiryIntervalSeconds;
		return this;
	}

	/**
	 * MQTT3.1.1 持久会话空闲过期时间（秒），0 表示不自动过期，默认 0。
	 */
	public MqttServerCreator v311IdleSessionTimeoutSeconds(long v311IdleSessionTimeoutSeconds) {
		this.v311IdleSessionTimeoutSeconds = v311IdleSessionTimeoutSeconds;
		return this;
	}

	/**
	 * 每会话在途消息上限，&lt;= 0 表示不限制，默认 1000。
	 */
	public MqttServerCreator maxInflightPerSession(int maxInflightPerSession) {
		this.maxInflightPerSession = maxInflightPerSession;
		return this;
	}

	/**
	 * 每客户端在线积压（待发送队列）上限，&lt;= 0 表示不限制，默认 1000。
	 */
	public MqttServerCreator maxPublishBacklogSize(int maxPublishBacklogSize) {
		this.maxPublishBacklogSize = maxPublishBacklogSize;
		return this;
	}

	public boolean isEnablePersistentSession() {
		return enablePersistentSession;
	}

	public int getMaxOfflineQueueSize() {
		return maxOfflineQueueSize;
	}

	public long getOfflineMessageTtlSeconds() {
		return offlineMessageTtlSeconds;
	}

	public boolean isMqueueStoreQos0() {
		return mqueueStoreQos0;
	}

	public long getSessionExpiryIntervalSeconds() {
		return sessionExpiryIntervalSeconds;
	}

	public long getV311IdleSessionTimeoutSeconds() {
		return v311IdleSessionTimeoutSeconds;
	}

	public int getMaxInflightPerSession() {
		return maxInflightPerSession;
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
	 * @param publishRetryCount 重传次数上限，&lt;= 0 表示不重传
	 * @return this
	 */
	public MqttServerCreator publishRetryCount(int publishRetryCount) {
		this.publishRetryCount = publishRetryCount;
		return this;
	}

	/**
	 * 设置 QoS1/2 消息重传间隔。
	 *
	 * @param publishRetryIntervalSecs 重传间隔（秒）
	 * @return this
	 */
	public MqttServerCreator publishRetryIntervalSecs(int publishRetryIntervalSecs) {
		this.publishRetryIntervalSecs = publishRetryIntervalSecs;
		return this;
	}

	public int getMaxPublishBacklogSize() {
		return maxPublishBacklogSize;
	}

	public IMqttSessionListener getSessionListener() {
		return sessionListener;
	}

	public MqttServerCreator sessionListener(IMqttSessionListener sessionListener) {
		this.sessionListener = sessionListener;
		return this;
	}

	public IMqttMessageListener getMessageListener() {
		return messageListener;
	}

	public MqttServerCreator messageListener(IMqttMessageListener messageListener) {
		this.messageListener = messageListener;
		return this;
	}

	public IMqttConnectStatusListener getConnectStatusListener() {
		return connectStatusListener;
	}

	public MqttServerCreator connectStatusListener(IMqttConnectStatusListener connectStatusListener) {
		this.connectStatusListener = connectStatusListener;
		return this;
	}

	public boolean isDebug() {
		return debug;
	}

	public MqttServerCreator debug() {
		this.debug = true;
		return this;
	}

	public int getMaxClientIdLength() {
		return maxClientIdLength;
	}

	public MqttServerCreator maxClientIdLength(int maxClientIdLength) {
		this.maxClientIdLength = maxClientIdLength;
		return this;
	}

	public String getNodeName() {
		return nodeName;
	}

	public MqttServerCreator nodeName(String nodeName) {
		this.nodeName = nodeName;
		return this;
	}

	public boolean isUseQueueSend() {
		return useQueueSend;
	}

	public MqttServerCreator useQueueSend(boolean useQueueSend) {
		this.useQueueSend = useQueueSend;
		return this;
	}

	public boolean isUseQueueDecode() {
		return useQueueDecode;
	}

	public MqttServerCreator useQueueDecode(boolean useQueueDecode) {
		this.useQueueDecode = useQueueDecode;
		return this;
	}

	public boolean isStatEnable() {
		return statEnable;
	}

	public MqttServerCreator statEnable() {
		return statEnable(true);
	}

	public MqttServerCreator statEnable(boolean enable) {
		this.statEnable = enable;
		return this;
	}

	public MqttServerCreator tioConfigCustomize(Consumer<TioServerConfig> tioConfigCustomize) {
		this.tioConfigCustomize = tioConfigCustomize;
		return this;
	}

	public MqttMessageInterceptors getMessageInterceptors() {
		return messageInterceptors;
	}

	public MqttServerCreator addInterceptor(IMqttMessageInterceptor interceptor) {
		this.messageInterceptors.add(interceptor);
		return this;
	}

	public SynThreadPoolExecutor getTioExecutor() {
		return tioExecutor;
	}

	public MqttServerCreator tioExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("tioExecutor poolSize must be greater than zero.");
		}
		return tioExecutor(ThreadUtils.getTioExecutor(poolSize));
	}

	public MqttServerCreator tioExecutor(SynThreadPoolExecutor tioExecutor) {
		this.tioExecutor = tioExecutor;
		return this;
	}

	public ExecutorService getGroupExecutor() {
		return groupExecutor;
	}

	public MqttServerCreator groupExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("groupExecutor poolSize must be greater than zero.");
		}
		return groupExecutor(ThreadUtils.getGroupExecutor(poolSize));
	}

	public MqttServerCreator groupExecutor(ExecutorService groupExecutor) {
		this.groupExecutor = groupExecutor;
		return this;
	}

	public ExecutorService getMqttExecutor() {
		return mqttExecutor;
	}

	public MqttServerCreator mqttExecutorSize(int poolSize) {
		if (poolSize <= 0) {
			throw new IllegalArgumentException("poolSize must be greater than zero.");
		}
		return mqttExecutor(ThreadUtils.getBizExecutor(poolSize));
	}

	public MqttServerCreator mqttExecutor(ExecutorService mqttExecutor) {
		this.mqttExecutor = mqttExecutor;
		return this;
	}

	public TimerTaskService getTaskService() {
		return taskService;
	}

	public MqttServerCreator taskService(TimerTaskService taskService) {
		this.taskService = taskService;
		this.taskServiceOwned = false; // 外部实例不归本服务端关闭
		return this;
	}

	/**
	 * taskService 是否由本服务端创建并持有（自建实例才由 stop 负责关闭）。
	 *
	 * @return 是否自建
	 */
	public boolean isTaskServiceOwned() {
		return taskServiceOwned;
	}

	public JsonAdapter getJsonAdapter() {
		return jsonAdapter;
	}

	public MqttServerCreator jsonAdapter(JsonAdapter jsonAdapter) {
		this.jsonAdapter = JsonUtil.getJsonAdapter(jsonAdapter);
		return this;
	}

	public boolean isProxyProtocolEnabled() {
		return proxyProtocolOn;
	}

	public MqttServerCreator proxyProtocolEnable() {
		return proxyProtocolEnable(true);
	}

	public MqttServerCreator proxyProtocolEnable(boolean proxyProtocolOn) {
		this.proxyProtocolOn = proxyProtocolOn;
		return this;
	}

	public MqttSerializer getMqttSerializer() {
		return mqttSerializer;
	}

	public MqttServerCreator mqttSerializer(MqttSerializer mqttSerializer) {
		this.mqttSerializer = mqttSerializer;
		return this;
	}

	public MqttServerProperties getMqttServerProperties() {
		return properties;
	}

	public MqttServerCreator properties(Consumer<MqttServerProperties> consumer) {
		consumer.accept(this.properties);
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
	 * @return MqttServerCreator
	 */
	public MqttServerCreator shutdownTimeoutSec(int shutdownTimeoutSec) {
		if (shutdownTimeoutSec <= 0) {
			throw new IllegalArgumentException("shutdownTimeoutSec must be greater than 0");
		}
		this.shutdownTimeoutSec = shutdownTimeoutSec;
		return this;
	}

	public MqttServerCreator enableMqtt() {
		return enableMqtt(MqttProtocolListener.Builder::build);
	}

	public MqttServerCreator enableMqtt(int port) {
		return enableMqtt(builder -> builder.serverNode(port).build());
	}

	public MqttServerCreator enableMqtt(Function<MqttProtocolListener.Builder, MqttProtocolListener> function) {
		return addMqttProtocolListener(function.apply(MqttProtocolListener.mqttBuilder()));
	}

	public MqttServerCreator enableMqttSsl(Function<MqttProtocolListener.SslBuilder, MqttProtocolListener> function) {
		return addMqttProtocolListener(function.apply(MqttProtocolListener.mqttSslBuilder()));
	}

	public MqttServerCreator enableMqttWs() {
		return enableMqttWs(MqttProtocolListener.Builder::build);
	}

	public MqttServerCreator enableMqttWs(int port) {
		return enableMqttWs(builder -> builder.serverNode(port).build());
	}

	public MqttServerCreator enableMqttWs(Function<MqttProtocolListener.Builder, MqttProtocolListener> function) {
		return addMqttProtocolListener(function.apply(MqttProtocolListener.wsBuilder()));
	}

	public MqttServerCreator enableMqttWss(Function<MqttProtocolListener.SslBuilder, MqttProtocolListener> function) {
		return addMqttProtocolListener(function.apply(MqttProtocolListener.wssBuilder()));
	}

	public MqttServerCreator enableMqttHttpApi() {
		return enableMqttHttpApi(MqttHttpApiListener.Builder::build);
	}

	public MqttServerCreator enableMqttHttpApi(int port) {
		return enableMqttHttpApi(builder -> builder.serverNode(port).build());
	}

	public MqttServerCreator enableMqttHttpApi(Function<MqttHttpApiListener.Builder, MqttHttpApiListener> function) {
		return addMqttProtocolListener(function.apply(MqttHttpApiListener.builder()));
	}

	private MqttServerCreator addMqttProtocolListener(IMqttProtocolListener listener) {
		boolean contains = this.listeners.contains(listener);
		if (contains) {
			String protocolName = listener.getProtocol().name();
			Node serverNode = listener.getServerNode();
			throw new IllegalStateException("Mqtt protocol:" + protocolName + " serverNode:" + serverNode + " already exists");
		}
		this.listeners.add(listener);
		return this;
	}

	/**
	 * 注册关闭钩子，在 {@link MqttServer#stop()} 时依次执行（先于监听器与线程池关闭）。
	 * <p>
	 * 用于释放 broker / 上层扩展自己装配的资源，例如规则引擎持有的 MqttClient 与 HTTP 客户端。
	 * </p>
	 *
	 * @param hook 关闭钩子
	 * @return this
	 */
	public MqttServerCreator addShutdownHook(Runnable hook) {
		if (hook != null) {
			this.shutdownHooks.add(hook);
		}
		return this;
	}

	/**
	 * 获取全部关闭钩子。
	 *
	 * @return 关闭钩子列表
	 */
	public List<Runnable> getShutdownHooks() {
		return shutdownHooks;
	}

	public MqttServer build() {
		// 默认的节点名称，用于集群
		if (StrUtil.isBlank(this.nodeName)) {
			this.nodeName = StrUtil.getNanoId();
		}
		if (this.uniqueIdService == null) {
			this.uniqueIdService = new DefaultMqttServerUniqueIdServiceImpl();
		}
		if (this.sessionManager == null) {
			this.sessionManager = new InMemoryMqttSessionManager(
				this.maxOfflineQueueSize,
				this.offlineMessageTtlSeconds * 1000L,
				this.maxInflightPerSession,
				this.maxPublishBacklogSize
			);
		}
		// 消息存储：统一走 getOrCreateMessageStore，集群模式在 build 之前已包装过
		getOrCreateMessageStore();
		// taskService：会话过期、遗嘱延迟都要靠它真正到期触发，必须早于两个调度器创建
		if (this.taskService == null) {
			this.taskService = new DefaultTimerTaskService(200L, 60);
		}
		if (this.willDelayScheduler == null) {
			this.willDelayScheduler = new WillDelayScheduler(this.taskService);
		}
		if (this.connectStatusListener == null) {
			this.connectStatusListener = new DefaultMqttConnectStatusListener();
		}
		// tioExecutor
		if (this.tioExecutor == null) {
			this.tioExecutor = ThreadUtils.getTioExecutor();
		}
		// groupExecutor
		if (this.groupExecutor == null) {
			this.groupExecutor = ThreadUtils.getGroupExecutor();
		}
		// 业务线程池
		if (this.mqttExecutor == null) {
			this.mqttExecutor = ThreadUtils.getBizExecutor(ThreadUtils.MAX_POOL_SIZE_FOR_TIO);
		}
		// 序列化
		if (this.mqttSerializer == null) {
			this.mqttSerializer = new MqttJsonSerializer();
		}
		// 监听器为空，开启默认的 mqtt server
		if (this.listeners.isEmpty()) {
			this.enableMqtt();
		}
		// PR9：初始化 Session Expire Scheduler（不依赖 mqttServer，注入操作延迟到 build 末尾）
		if (this.sessionExpireScheduler == null) {
			this.sessionExpireScheduler = new SessionExpireScheduler(this.sessionManager, this.taskService);
		}
		// AckService
		DefaultMqttServerProcessor serverProcessor = new DefaultMqttServerProcessor(this, this.taskService, mqttExecutor);
		// 1. 处理消息
		TioServerHandler handler = new MqttServerAioHandler(this, serverProcessor);
		// 2. t-io 监听
		TioServerListener listener = new MqttServerAioListener(this);
		// 3. t-io 配置：把 Creator 持有的线程池传给真正的使用方，
		// 否则 TioServerConfig 会自建默认池，而 Creator 的池闲置且无人关闭。
		TioServerConfig tioConfig = new TioServerConfig(this.name, handler, listener,
			this.tioExecutor, this.groupExecutor);
		tioConfig.setUseQueueDecode(this.useQueueDecode);
		tioConfig.setUseQueueSend(this.useQueueSend);
		tioConfig.setTaskService(this.taskService);
		tioConfig.setShutdownTimeoutSec(this.shutdownTimeoutSec);
		tioConfig.statOn = this.statEnable;
		// 4. mqtt 消息最大长度，小于 1 则使用默认的，可通过 property tio.default.read.buffer.size 设置默认大小
		if (this.readBufferSize > 0) {
			tioConfig.setReadBufferSize(this.readBufferSize);
		}
		// 5. 是否开启代理协议
		tioConfig.enableProxyProtocol(this.proxyProtocolOn);
		// 6. 设置 t-io 心跳 timeout
		if (this.heartbeatTimeout != null && this.heartbeatTimeout > 0) {
			tioConfig.setHeartbeatTimeout(this.heartbeatTimeout);
		}
		tioConfig.setHeartbeatBackoff(this.keepaliveBackoff);
		tioConfig.setHeartbeatMode(HeartbeatMode.LAST_RESP);
		if (this.debug) {
			tioConfig.debug = true;
		}
		// 自定义处理
		if (this.tioConfigCustomize != null) {
			this.tioConfigCustomize.accept(tioConfig);
		}
		// 配置 json
		this.jsonAdapter(JsonUtil.getJsonAdapter(getJsonAdapter()));
		// MqttServer
		MqttProtocolListeners listeners = new MqttProtocolListeners(this, tioConfig, this.listeners);
		MqttServer mqttServer = new MqttServer(this, tioConfig, listeners);
		// 初始化消息管线，添加所有消息类型的处理器
		this.messagePipeline.addHandler(new ConnectMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new SubscribeMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new UnsubscribeMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new UpStreamMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new DownStreamMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new HttpApiMessageHandler(mqttServer));
		this.messagePipeline.addHandler(new DisconnectMessageHandler(mqttServer));
		// 1. 保留消息处理
		this.publishPipeline.addHandler(new RetainMessageHandler(this.messageStore, this.nodeName));
		// 2. 消息监听器（同步执行，避免二次 submit）
		this.publishPipeline.addHandler(new MessageListenerHandler(this.messageListener));
		// 3. 订阅转发（同步执行，避免二次 submit）
		this.publishPipeline.addHandler(new SubscriptionForwardHandler(this, mqttServer));
		// PR7：把 mqttServer 回填到所有 ACK 处理器，让它们可以调用 drainPublishBacklog。
		serverProcessor.setMqttServer(mqttServer);
		return mqttServer;
	}

	public MqttServer start() {
		MqttServer mqttServer = this.build();
		mqttServer.start();
		return mqttServer;
	}
}

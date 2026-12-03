/* Copyright (c) 2022 Peigen.info. All rights reserved. */

package org.dromara.mica.mqtt.client.solon.integration;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.dreamlu.mica.net.core.ssl.SSLEngineCustomizer;
import net.dreamlu.mica.net.core.ssl.SslConfig;
import net.dreamlu.mica.net.utils.hutool.ClassUtil;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import org.dromara.mica.mqtt.client.solon.MqttClientSubscribeListener;
import org.dromara.mica.mqtt.client.solon.MqttClientTemplate;
import org.dromara.mica.mqtt.client.solon.config.MqttClientConfiguration;
import org.dromara.mica.mqtt.client.solon.config.MqttClientProperties;
import org.dromara.mica.mqtt.client.solon.config.MqttClientPropertiesCustomizer;
import org.dromara.mica.mqtt.core.annotation.MqttClientSubscribe;
import org.dromara.mica.mqtt.core.client.*;
import org.dromara.mica.mqtt.core.deserialize.MqttDeserializer;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.BeanWrap;
import org.noear.solon.core.Plugin;
import org.noear.solon.core.bean.LifecycleBean;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * <b>(MqttClientPluginImpl)</b>
 *
 * @author Lihai、L.cm
 * @version 1.0.0
 * @since 2023/7/20
 */
@Slf4j
public class MqttClientPluginImpl implements Plugin {
	private final List<ExtractorClassTag<MqttClientSubscribe>> subscribeClassTags = new ArrayList<>();
	private final List<ExtractorMethodTag<MqttClientSubscribe>> subscribeMethodTags = new ArrayList<>();
	private AppContext context;

	@Override
	public void start(AppContext context) throws Throwable {
		this.context = context; //todo: 去掉 Solon.context() 写法，可同时兼容 2.5 之前与之后的版本 by noear,2023-09-15
		// 查找类上的 MqttClientSubscribe 注解
		context.beanBuilderAdd(MqttClientSubscribe.class, (clz, beanWrap, anno) -> {
			if (anno.enabled()) {
				subscribeClassTags.add(new ExtractorClassTag<>(clz, beanWrap, anno));
			}
		});
		// 查找方法上的 MqttClientSubscribe 注解
		context.beanExtractorAdd(MqttClientSubscribe.class, (bw, method, anno) -> {
			if (anno.enabled()) {
				subscribeMethodTags.add(new ExtractorMethodTag<>(bw, method, anno));
			}
		});
		context.lifecycle(-9, new LifecycleBean() {
			@Override
			public void start() throws Throwable {
				context.beanMake(MqttClientProperties.class);
				context.beanMake(MqttClientConfiguration.class);
				MqttClientProperties properties = context.getBean(MqttClientProperties.class);

				// 在 java 中自定义的配置
				List<MqttClientPropertiesCustomizer> clientPropertiesCustomizers = context.getBeansOfType(MqttClientPropertiesCustomizer.class);
				clientPropertiesCustomizers.forEach(customizer -> customizer.customize(properties));

				// 初始化 clientCreator
				MqttClientCreator clientCreator = getMqttClientCreator(properties);
				BeanWrap clientCreatorWrap = context.wrap(MqttClientCreator.class, clientCreator);
				context.putWrap(MqttClientCreator.class, clientCreatorWrap);

				// MqttClientTemplate init
				IMqttClientConnectListener clientConnectListener = context.getBean(IMqttClientConnectListener.class);
				MqttClientCustomizer customizers = context.getBean(MqttClientCustomizer.class);
				MqttClientTemplate clientTemplate = new MqttClientTemplate(clientCreator, clientConnectListener, customizers);
				BeanWrap mqttClientTemplateWrap = context.wrap(MqttClientTemplate.class, clientTemplate);
				context.putWrap(MqttClientSubscribe.DEFAULT_CLIENT_TEMPLATE_BEAN, mqttClientTemplateWrap);
				context.putWrap(MqttClientTemplate.class, mqttClientTemplateWrap);

				// ssl 自定义配置
				SslConfig sslConfig = clientCreator.getSslConfig();
				if (sslConfig != null) {
					SSLEngineCustomizer sslCustomizer = context.getBean(SSLEngineCustomizer.class);
					if (sslCustomizer != null) {
						sslConfig.setSslEngineCustomizer(sslCustomizer);
					}
				}

				// 客户端 session
				IMqttClientSession clientSession = context.getBean(IMqttClientSession.class);
				clientCreator.clientSession(clientSession);

				// 添加启动时的临时订阅
				subscribeDetector();

				// connect
				if (properties.isEnabled()) {
					clientTemplate.connect();
				}
			}
		});
	}

	private void subscribeDetector() {
		// 类级别的注解订阅
		subscribeClassTags.forEach(each -> {
			MqttClientSubscribe anno = each.getAnno();
			MqttClientTemplate clientTemplate = getMqttClientTemplate(anno);
			// 订阅的 topic 转换
			String[] topicFilters = getTopicFilters(anno.value());
			// 订阅
			IMqttClientMessageListener clientMessageListener = each.getBeanWrap().get();
			clientTemplate.addSubscriptionList(topicFilters, anno.qos(), clientMessageListener);
		});
		// 方法级别的注解订阅
		subscribeMethodTags.forEach(each -> {
			MqttClientSubscribe anno = each.getAnno();
			MqttClientTemplate clientTemplate = getMqttClientTemplate(anno);
			// 订阅的 topic 转换
			String[] topicTemplates = anno.value();
			String[] topicFilters = getTopicFilters(topicTemplates);
			// 自定义的反序列化，支持 solon bean 或者 无参构造器初始化
			Class<? extends MqttDeserializer> deserialized = anno.deserialize();
			MqttDeserializer deserializer = getMqttDeserializer(deserialized);
			// 构造监听器
			Object bean = each.getBw().get();
			Method method = each.getMethod();
			// 订阅
			MqttClientSubscribeListener listener = new MqttClientSubscribeListener(bean, method, topicTemplates, topicFilters, deserializer);
			clientTemplate.addSubscriptionList(topicFilters, anno.qos(), listener);
		});
	}

	@Override
	public void stop() throws Throwable {
		MqttClientTemplate clientTemplate = context.getBean(MqttClientTemplate.class);
		clientTemplate.destroy();
		log.info("mqtt client stop...");
	}

	private MqttClientTemplate getMqttClientTemplate(MqttClientSubscribe anno) {
		String beanName = anno.clientTemplateBean();
		// 添加对占位符的支持：gitee #ID7PF6 https://gitee.com/dromara/mica-mqtt/issues/ID7PF6
		String resolvedBeanName = getByCfgOrDef(beanName);
		return context.getBean(resolvedBeanName);
	}

	/**
	 * 获取解码器
	 *
	 * @param deserializerType deserializerType
	 * @return 解码器
	 */
	private MqttDeserializer getMqttDeserializer(Class<?> deserializerType) {
		BeanWrap beanWrap = context.getWrap(deserializerType);
		if (beanWrap == null) {
			return ClassUtil.newInstance(deserializerType);
		}
		return beanWrap.get();
	}

	private static MqttClientCreator getMqttClientCreator(MqttClientProperties properties) {
		MqttClientCreator clientCreator = MqttClient.create()
			.name(properties.getName())
			.ip(properties.getIp())
			.port(properties.getPort())
			.username(properties.getUsername())
			.password(properties.getPassword())
			.clientId(properties.getClientId())
			.bindIp(properties.getBindIp())
			.bindNetworkInterface(properties.getBindNetworkInterface())
			.bindPort(properties.getBindPort())
			.readBufferSize((int) DataSize.parse(properties.getReadBufferSize()).getBytes())
			.maxBytesInMessage((int) DataSize.parse(properties.getMaxBytesInMessage()).getBytes())
			.maxClientIdLength(properties.getMaxClientIdLength())
			.keepAliveSecs(properties.getKeepAliveSecs())
			.heartbeatMode(properties.getHeartbeatMode())
			.heartbeatTimeoutStrategy(properties.getHeartbeatTimeoutStrategy())
			.reconnect(properties.isReconnect())
			.reInterval(properties.getReInterval())
			.retryCount(properties.getRetryCount())
			.reSubscribeBatchSize(properties.getReSubscribeBatchSize())
			.version(properties.getVersion())
			.cleanStart(properties.isCleanStart())
			.sessionExpiryIntervalSecs(properties.getSessionExpiryIntervalSecs())
			.statEnable(properties.isStatEnable())
			.debug(properties.isDebug())
			.disconnectBeforeStop(properties.isDisconnectBeforeStop())
			.pendingPublishQueueEnabled(properties.isPendingPublishQueueEnabled())
			.pendingPublishQueueSize(properties.getPendingPublishQueueSize())
			.publishRetryCount(properties.getPublishRetryCount())
			.publishRetryIntervalSecs(properties.getPublishRetryIntervalSecs())
			.shutdownTimeoutSec(properties.getShutdownTimeoutSec());
		Integer timeout = properties.getTimeout();
		if (timeout != null && timeout > 0) {
			clientCreator.timeout(timeout);
		}
		Integer connAckTimeout = properties.getConnAckTimeout();
		if (connAckTimeout != null) {
			clientCreator.connAckTimeout(connAckTimeout);
		}
		// tio 编解码等线程数
		Integer tioExecutorSize = properties.getTioExecutorSize();
		if (tioExecutorSize != null && tioExecutorSize > 0) {
			clientCreator.tioExecutorSize(tioExecutorSize);
		}
		// AIO AsynchronousChannelGroup 的线程池
		Integer groupExecutorSize = properties.getGroupExecutorSize();
		if (groupExecutorSize != null && groupExecutorSize > 0) {
			clientCreator.groupExecutorSize(groupExecutorSize);
		}
		// mqtt 业务线程数
		Integer bizThreadPoolSize = properties.getBizThreadPoolSize();
		if (bizThreadPoolSize != null && bizThreadPoolSize > 0) {
			clientCreator.mqttExecutorSize(bizThreadPoolSize);
		}
		// mqtt 工作线程数
		Integer mqttExecutorSize = properties.getMqttExecutorSize();
		if (mqttExecutorSize != null && mqttExecutorSize > 0) {
			clientCreator.mqttExecutorSize(mqttExecutorSize);
		}
		// 开启 ssl
		MqttClientProperties.Ssl ssl = properties.getSsl();
		if (ssl.isEnabled()) {
			// 配置 ssl 证书
			SslConfig sslConfig = SslConfig.forClient(
				ssl.getKeystorePath(), ssl.getKeystorePass(),
				ssl.getTruststorePath(), ssl.getTruststorePass()
			);
			// 配置 ssl 参数
			sslConfig.setProtocols(ssl.getProtocols());
			sslConfig.setCipherSuites(ssl.getCipherSuites());
			sslConfig.setEndpointIdentificationAlgorithm(ssl.getEndpointIdentificationAlgorithm());
			sslConfig.setServerName(ssl.getServerName());
			clientCreator.sslConfig(sslConfig);
		}
		// 构造遗嘱消息
		MqttClientProperties.WillMessage willMessage = properties.getWillMessage();
		if (willMessage != null && StrUtil.isNotBlank(willMessage.getTopic())) {
			clientCreator.willMessage(builder -> {
				builder.topic(willMessage.getTopic())
					.qos(willMessage.getQos())
					.retain(willMessage.isRetain());
				if (StrUtil.isNotBlank(willMessage.getMessage())) {
					builder.messageText(willMessage.getMessage());
				}
			});
		}
		return clientCreator;
	}

	private String[] getTopicFilters(String[] topicTemplates) {
		// 1. 替换 solon cfg 变量
		// 2. 替换订阅中的其他变量
		return Arrays.stream(topicTemplates)
			.map(this::getByCfgOrDef)
			.map(TopicUtil::getTopicFilter)
			.toArray(String[]::new);
	}

	private String getByCfgOrDef(String value) {
		return Optional.ofNullable(context.cfg().getByTmpl(value)).orElse(value);
	}

	@Data
	@RequiredArgsConstructor
	private static class ExtractorClassTag<T> {
		private final Class<?> clz;
		private final BeanWrap beanWrap;
		private final T anno;
	}

	@Data
	@RequiredArgsConstructor
	private static class ExtractorMethodTag<T> {
		private final BeanWrap bw;
		private final Method method;
		private final T anno;
	}
}

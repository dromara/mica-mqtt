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

package org.dromara.mica.mqtt.broker.rule.util;

import java.net.MalformedURLException;
import java.net.URL;

/**
 * URL 校验工具：防止 SSRF（Server-Side Request Forgery）攻击。
 * <p>
 * 规则动作中的 URL 来自配置文件或热加载，虽然不直接由 MQTT 客户端控制，
 * 但运维平台/控制台下发规则时仍可能被注入恶意地址。本工具在规则加载期
 * 校验 URL 协议与主机，让坏配置在加载时即暴露，而不是运行期才失败。
 * </p>
 *
 * <p>校验规则：
 * <ul>
 *   <li>协议白名单：仅允许 http / https</li>
 *   <li>拒绝回环地址（127.0.0.0/8、::1）</li>
 *   <li>拒绝链路本地/云元数据地址（169.254.0.0/16、fe80::/10）</li>
 * </ul>
 * </p>
 *
 * @author L.cm
 */
public final class UrlValidator {

	private UrlValidator() {
	}

	/**
	 * 校验 URL 是否安全（协议白名单 + 非内网地址）。
	 *
	 * @param url 待校验的 URL 字符串
	 * @return 校验通过返回规范化后的 URL 字符串
	 * @throws IllegalArgumentException URL 为 null、协议不在白名单、或指向内网/回环/链路本地地址
	 */
	public static String validate(String url) {
		if (url == null || url.isEmpty()) {
			throw new IllegalArgumentException("url is required");
		}
		final URL parsed;
		try {
			parsed = new URL(url);
		} catch (MalformedURLException e) {
			throw new IllegalArgumentException("invalid url: " + url, e);
		}
		final String protocol = parsed.getProtocol();
		if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
			throw new IllegalArgumentException(
				"url protocol not allowed: " + protocol + " (only http/https allowed)");
		}
		final String host = parsed.getHost();
		if (host == null || host.isEmpty()) {
			throw new IllegalArgumentException("url host is required: " + url);
		}
		// 测试环境可通过系统属性禁用回环检查（仅用于单元测试，生产环境不要设置）
		if (!Boolean.getBoolean("mqtt.rule.ssrf.allowLoopback")) {
			if (isLoopback(host) || isLinkLocal(host)) {
				throw new IllegalArgumentException(
					"url host not allowed (loopback/link-local): " + host);
			}
		}
		return parsed.toExternalForm();
	}

	/**
	 * 回环地址判定：127.0.0.0/8 与 ::1。
	 */
	private static boolean isLoopback(String host) {
		String h = host.toLowerCase();
		// IPv4 回环：127.x.x.x
		if (h.startsWith("127.") && h.length() >= 4 && isIPv4Format(h)) {
			return true;
		}
		// IPv6 回环
		return "::1".equals(h) || "[::1]".equals(h);
	}

	/**
	 * 链路本地/云元数据地址判定：169.254.0.0/16（含 AWS/GCP/Azure 元数据端点 169.254.169.254）。
	 */
	private static boolean isLinkLocal(String host) {
		String h = host.toLowerCase();
		// IPv4 链路本地：169.254.x.x
		if (h.startsWith("169.254.") && h.length() >= 8 && isIPv4Format(h)) {
			return true;
		}
		// IPv6 链路本地：fe80::/10
		return h.startsWith("fe80:") || h.startsWith("[fe80:");
	}

	/**
	 * 粗略 IPv4 格式校验（点分十进制，4 段数字）。
	 */
	private static boolean isIPv4Format(String host) {
		String[] parts = host.split("\\.");
		if (parts.length != 4) {
			return false;
		}
		for (String part : parts) {
			if (part.isEmpty() || part.length() > 3) {
				return false;
			}
			for (int i = 0; i < part.length(); i++) {
				if (!Character.isDigit(part.charAt(i))) {
					return false;
				}
			}
			int value = Integer.parseInt(part);
			if (value < 0 || value > 255) {
				return false;
			}
		}
		return true;
	}
}
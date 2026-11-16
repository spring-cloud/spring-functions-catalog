/*
 * Copyright 2016-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.cloud.fn.supplier.zeromq;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZFrame;
import org.zeromq.ZMQ;
import org.zeromq.ZMonitor;
import org.zeromq.ZMsg;
import reactor.core.publisher.Flux;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.messaging.Message;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author Daniel Frey
 * @author Artem Bilan
 * @since 3.1.0
 */
@SpringBootTest(properties = { "zeromq.supplier.topics=test-topic",
		"logging.level.org.springframework.integration.zeromq=DEBUG" })
@DirtiesContext
public class ZeroMqSupplierConfigurationTests {

	private static final ZContext CONTEXT = new ZContext();

	private static ZMQ.Socket socket;

	private static ZMonitor socketMonitor;

	private static int bindPort;

	@Autowired
	Supplier<Flux<Message<?>>> subject;

	@Autowired
	ZeroMqSourceTestApplication testApplication;

	@BeforeAll
	static void setup() {
		socket = CONTEXT.createSocket(SocketType.XPUB);
		socket.setReceiveTimeOut(30_000);
		socketMonitor = monitor(CONTEXT, socket);
		bindPort = socket.bindToRandomPort("tcp://*");
	}

	@DynamicPropertySource
	static void zeromqConnectUrl(DynamicPropertyRegistry dynamicPropertyRegistry) {
		dynamicPropertyRegistry.add("zeromq.supplier.connectUrl", () -> "tcp://localhost:" + bindPort);
	}

	@AfterAll
	static void tearDown() {
		socketMonitor.close();
		socket.close();
		CONTEXT.close();
	}

	@Test
	void testSubscriptionConfiguration() throws Exception {
		CompletableFuture<Message<?>> received = this.subject.get().next().toFuture();

		// XPUB emits the subscription frame once the SUB is connected and subscribed,
		// so a single publish afterward is not lost to the "slow joiner"
		byte[] subscription = socket.recv();
		assertThat(subscription).as(() -> diagnostics()).isNotNull();
		assertThat(subscription[0]).isEqualTo((byte) 1);
		assertThat(new String(subscription, 1, subscription.length - 1, ZMQ.CHARSET)).isEqualTo("test-topic");

		ZMsg msg = ZMsg.newStringMsg("test");
		msg.wrap(new ZFrame("test-topic"));
		msg.send(socket);

		assertThat(received.get(30, TimeUnit.SECONDS).getPayload())
			.asInstanceOf(InstanceOfAssertFactories.type(byte[].class))
			.isEqualTo("test".getBytes(ZMQ.CHARSET));
	}

	private String diagnostics() {
		ZeroMqSourceTestApplication app = this.testApplication;
		boolean subSocketConfigured = app.subSocketConfigured.getCount() == 0;
		return """
				The SUB socket has not subscribed.
				SUB socket configured: %s (on thread: %s)
				SUB socket events: %s
				XPUB socket events: %s""".formatted(subSocketConfigured, app.subSocketThread,
				subSocketConfigured ? drainEvents(app.subSocketMonitor) : "n/a", drainEvents(socketMonitor));
	}

	private static ZMonitor monitor(ZContext context, ZMQ.Socket socketToMonitor) {
		return new ZMonitor(context, socketToMonitor).add(ZMonitor.Event.ALL).start();
	}

	private static List<String> drainEvents(ZMonitor monitor) {
		List<String> events = new ArrayList<>();
		ZMonitor.ZEvent event;
		while ((event = monitor.nextEvent(false)) != null) {
			events.add(event.toString());
		}
		return events;
	}

	@SpringBootApplication
	public static class ZeroMqSourceTestApplication {

		final CountDownLatch subSocketConfigured = new CountDownLatch(1);

		volatile String subSocketThread;

		volatile ZMonitor subSocketMonitor;

		@Bean
		Consumer<ZMQ.Socket> socketConfigurer(ZContext zContext) {
			return (subSocket) -> {
				this.subSocketThread = Thread.currentThread().getName();
				this.subSocketMonitor = monitor(zContext, subSocket);
				this.subSocketConfigured.countDown();
			};
		}

	}

}

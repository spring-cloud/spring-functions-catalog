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

package org.springframework.cloud.fn.consumer.zeromq;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;
import org.zeromq.ZMonitor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * @author Daniel Frey
 * @author Artem Bilan
 */
@SpringBootTest(properties = { "zeromq.consumer.topic='test-topic'",
		"logging.level.org.springframework.integration.zeromq=DEBUG" })
@DirtiesContext
public class ZeroMqConsumerConfigurationTests {

	/**
	 * Short handshake timeout, so a stalled ZMTP handshake fails and the PUB side
	 * reconnects instead of waiting for the default 30 seconds (longer than the test
	 * timeout).
	 */
	private static final int HANDSHAKE_IVL = 2000;

	private static final Queue<String> ZMQ_THREAD_ERRORS = new ConcurrentLinkedQueue<>();

	private static final ZContext CONTEXT = new ZContext();

	private static ZMQ.Socket socket;

	private static ZMonitor socketMonitor;

	private static int bindPort;

	@Autowired
	Function<Flux<Message<?>>, Mono<Void>> subject;

	@Autowired
	ZeroMqConsumerTestApplication testApplication;

	@BeforeAll
	static void setup() {
		recordZmqThreadErrors(CONTEXT, "test");
		socket = CONTEXT.createSocket(SocketType.SUB);
		socket.setReceiveTimeOut(1000);
		socket.setHandshakeIvl(HANDSHAKE_IVL);
		socketMonitor = monitor(CONTEXT, socket);
		bindPort = socket.bindToRandomPort("tcp://*");
		socket.subscribe("test-topic");
	}

	@DynamicPropertySource
	static void zeromqConnectUrl(DynamicPropertyRegistry dynamicPropertyRegistry) {
		dynamicPropertyRegistry.add("zeromq.consumer.connectUrl", () -> "tcp://localhost:" + bindPort);
	}

	@AfterAll
	static void tearDown() {
		socketMonitor.close();
		socket.close();
		CONTEXT.close();
	}

	@Test
	void testMessageHandlerConfiguration() {
		Message<?> testMessage = MessageBuilder.withPayload("test").setHeader("topic", "test-topic").build();

		try {
			await().atMost(Duration.ofSeconds(20))
				.pollInSameThread()
				.pollDelay(Duration.ofMillis(100))
				.untilAsserted(() -> {
					subject.apply(Flux.just(testMessage)).subscribe();
					String topic = socket.recvStr();
					assertThat(topic).isEqualTo("test-topic");
					assertThat(socket.recvStr()).isEmpty();
					assertThat(socket.recvStr()).isEqualTo("test");
				});
			// Successful runs also print the events, to see whether a stalled handshake
			// has been recovered
			System.out.println(diagnostics());
		}
		catch (Throwable ex) {
			throw new AssertionError(diagnostics(), ex);
		}
	}

	private String diagnostics() {
		ZeroMqConsumerTestApplication app = this.testApplication;
		boolean pubSocketConfigured = app.pubSocketConfigured.getCount() == 0;
		return """
				ZeroMQ diagnostics:
				PUB socket configured: %s (on thread: %s)
				PUB socket events: %s
				SUB socket events: %s
				ZeroMQ thread errors: %s
				Threads:
				%s""".formatted(pubSocketConfigured, app.pubSocketThread,
				pubSocketConfigured ? drainEvents(app.pubSocketMonitor) : "n/a", drainEvents(socketMonitor),
				ZMQ_THREAD_ERRORS, threadDump());
	}

	private static void recordZmqThreadErrors(ZContext context, String contextName) {
		context.setNotificationExceptionHandler(
				(thread, ex) -> ZMQ_THREAD_ERRORS.add("[%s] %s: %s".formatted(contextName, thread.getName(), ex)));
		context.setUncaughtExceptionHandler((thread, ex) -> ZMQ_THREAD_ERRORS
			.add("[%s] uncaught on %s: %s".formatted(contextName, thread.getName(), ex)));
	}

	private static String threadDump() {
		StringBuilder dump = new StringBuilder();
		for (ThreadInfo threadInfo : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) {
			dump.append('"')
				.append(threadInfo.getThreadName())
				.append("\" ")
				.append(threadInfo.getThreadState())
				.append('\n');
			for (StackTraceElement element : threadInfo.getStackTrace()) {
				dump.append("\tat ").append(element).append('\n');
			}
		}
		return dump.toString();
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
	public static class ZeroMqConsumerTestApplication {

		final CountDownLatch pubSocketConfigured = new CountDownLatch(1);

		volatile String pubSocketThread;

		volatile ZMonitor pubSocketMonitor;

		@Bean
		static BeanPostProcessor zContextErrorsRecorder() {
			return new BeanPostProcessor() {

				@Override
				public Object postProcessAfterInitialization(Object bean, String beanName) {
					if (bean instanceof ZContext zContext) {
						recordZmqThreadErrors(zContext, beanName);
					}
					return bean;
				}

			};
		}

		@Bean
		Consumer<ZMQ.Socket> socketConfigurer(ZContext zContext) {
			return (pubSocket) -> {
				pubSocket.setHandshakeIvl(HANDSHAKE_IVL);
				this.pubSocketThread = Thread.currentThread().getName();
				this.pubSocketMonitor = monitor(zContext, pubSocket);
				this.pubSocketConfigured.countDown();
			};
		}

	}

}

package io.openems.edge.evse.chargepoint.zaptec;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Source;
import org.apache.qpid.proton.engine.BaseHandler;
import org.apache.qpid.proton.engine.Event;
import org.apache.qpid.proton.engine.SslDomain;
import org.apache.qpid.proton.reactor.Reactor;
import org.apache.qpid.proton.reactor.ReactorOptions;

class ZaptecServiceBusClient implements AutoCloseable {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(
                    ZaptecServiceBusClient.class);

    private static final int PORT = 5671;
    private static final int IDLE_TIMEOUT_MS = 30000;
    private static final int CONNECT_TIMEOUT_MS = 30000;
    private static final int MAX_MESSAGE_SIZE = 2 * 1024 * 1024;
    private static final int INITIAL_BACKOFF_MS = 5000;
    private static final int MAX_BACKOFF_MS = 60000;

    enum Status {
        DISABLED,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        STOPPED
    }

    record Credentials(
            String host,
            String address,
            String username,
            String password) {

        Credentials {
            Objects.requireNonNull(host);
            Objects.requireNonNull(address);
            Objects.requireNonNull(username);
            Objects.requireNonNull(password);

            if (host.isBlank() || address.isBlank()
                    || username.isBlank() || password.isBlank()) {
                throw new IllegalArgumentException(
                        "Incomplete Service Bus credentials");
            }
        }

        @Override
        public String toString() {
            return "Service Bus credentials [redacted]";
        }
    }

    private final Credentials credentials;
    private final String chargerId;
    private final Consumer<ZaptecMessageDecoder.Observation>
            observationConsumer;

    private volatile Status status = Status.DISABLED;

    private final java.util.concurrent.atomic.AtomicLong
            connectionGeneration =
                    new java.util.concurrent.atomic.AtomicLong();

    long getConnectionGeneration() {
        return this.connectionGeneration.get();
    }
    private volatile boolean running;
    private volatile Reactor reactor;
    private volatile long receivedMessages;
    private volatile long lastMessageReceivedAt;
    private volatile long rejectedMessages;

    private Thread worker;

    ZaptecServiceBusClient(
            Credentials credentials,
            String chargerId,
            Consumer<ZaptecMessageDecoder.Observation>
                    observationConsumer) {

        this.credentials = Objects.requireNonNull(credentials);
        this.chargerId = Objects.requireNonNull(chargerId);
        this.observationConsumer =
                Objects.requireNonNull(observationConsumer);
    }

    synchronized void start() {
        if (this.worker != null && this.worker.isAlive()) {
            return;
        }

        this.running = true;
        this.status = Status.CONNECTING;

        this.worker = new Thread(
                this::runWorker, "Zaptec-ServiceBus");

        this.worker.setDaemon(true);
        this.worker.start();
    }

    Status getStatus() {
        return this.status;
    }

    long getReceivedMessages() {
        return this.receivedMessages;
    }

    long getLastMessageReceivedAt() {
        return this.lastMessageReceivedAt;
    }

    long getRejectedMessages() {
        return this.rejectedMessages;
    }

    private void runWorker() {
        int backoff = INITIAL_BACKOFF_MS;

        try {
            while (this.running) {
                this.status = Status.CONNECTING;

                var handler = new ReceiverHandler();
                long startedAt = System.nanoTime();

                try {
                    var options = new ReactorOptions();
                    options.setEnableSaslByDefault(false);

                    var current = Proton.reactor(options, handler);
                    this.reactor = current;

                    try {
                        current.setTimeout(1000);
                        current.start();
                        LOG.debug("Zaptec AMQP connection attempt started");

                        while (this.running
                                && !handler.failed
                                && current.process()) {

                            long elapsedMs =
                                    (System.nanoTime() - startedAt)
                                            / 1_000_000L;

                            if (!handler.connected
                                    && elapsedMs > CONNECT_TIMEOUT_MS) {
                                break;
                            }
                        }

                    } finally {
                        LOG.debug(
                                "Zaptec AMQP reactor ended: running={}, failed={}, connected={}",
                                this.running, handler.failed,
                                handler.connected);
                        try {
                            current.stop();
                        } finally {
                            current.free();
                            this.reactor = null;
                        }
                    }

                } catch (Exception e) {
                    if (this.running) {
                        LOG.warn(
                                "Zaptec AMQP connection attempt failed: {}",
                                e.getClass().getSimpleName());
                    }
                }

                if (!this.running) {
                    break;
                }

                this.status = Status.RECONNECTING;

                if (handler.connectedAtNanos != 0
                        && System.nanoTime()
                                - handler.connectedAtNanos
                                > 60_000_000_000L) {
                    backoff = INITIAL_BACKOFF_MS;
                }

                try {
                    LOG.debug(
                            "Zaptec AMQP reconnect in {} ms", backoff);
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    if (!this.running) {
                        break;
                    }
                }

                backoff = Math.min(
                        backoff * 2, MAX_BACKOFF_MS);
            }

        } finally {
            this.running = false;
            this.status = Status.STOPPED;
        }
    }

    @Override
    public synchronized void close() {
        this.running = false;

        var current = this.reactor;
        if (current != null) {
            current.wakeup();
        }

        if (this.worker != null) {
            this.worker.interrupt();
        } else {
            this.status = Status.STOPPED;
        }
    }

    private final class ReceiverHandler extends BaseHandler {

        private boolean connected;
        private boolean failed;
        private long connectedAtNanos;

        private final ByteArrayOutputStream messageBuffer =
                new ByteArrayOutputStream();

        private boolean oversized;

        @Override
        public void onReactorInit(Event event) {
            LOG.trace("Zaptec AMQP reactor initialized");
            event.getReactor().connectionToHost(
                    credentials.host(), PORT, this);
        }

        @Override
        public void onConnectionInit(Event event) {
            LOG.trace("Zaptec AMQP connection initialized");
            var connection = event.getConnection();

            connection.setContainer(
                    "openems-zaptec-" + UUID.randomUUID());

            connection.setHostname(credentials.host());
            connection.open();

            var session = connection.session();
            session.open();

            var receiver = session.receiver("zaptec-observations");

            var source = new Source();
            source.setAddress(credentials.address());

            receiver.setSource(source);
            receiver.open();
        }

        @Override
        public void onConnectionBound(Event event) {
            LOG.trace("Zaptec AMQP connection bound");
            var transport = event.getTransport();

            var domain = Proton.sslDomain();
            domain.init(SslDomain.Mode.CLIENT);

            try {
                domain.setSslContext(
                        javax.net.ssl.SSLContext.getDefault());
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(
                        "Default SSLContext unavailable", e);
            }

            domain.setPeerAuthentication(
                    SslDomain.VerifyMode.VERIFY_PEER_NAME);

            // SASL wraps AMQP; TLS must wrap both.
            var sasl = transport.sasl();
            sasl.client();
            sasl.setRemoteHostname(credentials.host());
            sasl.plain(credentials.username(),
                    credentials.password());

            transport.ssl(domain, Proton.sslPeerDetails(
                    credentials.host(), PORT));

            transport.setIdleTimeout(IDLE_TIMEOUT_MS);
        }

        @Override
        public void onLinkRemoteOpen(Event event) {
            LOG.trace("Zaptec AMQP remote link opened");
            var receiver = event.getReceiver();

            if (receiver == null) {
                return;
            }

            if (receiver.getRemoteSource() == null) {
                this.failConnection();
                return;
            }

            this.connected = true;
            this.connectedAtNanos = System.nanoTime();
            final long generation =
                    connectionGeneration.incrementAndGet();
            status = Status.CONNECTED;

            LOG.info(
                    "Zaptec AMQP connected (generation {})",
                    generation);

            receiver.flow(32);
        }

        @Override
        public void onDelivery(Event event) {
            var receiver = event.getReceiver();
            var delivery = event.getDelivery();

            if (receiver == null || delivery == null
                    || !delivery.isReadable()) {
                return;
            }

            byte[] chunk = new byte[8192];

            while (delivery.pending() > 0) {
                int count = receiver.recv(
                        chunk, 0,
                        Math.min(chunk.length, delivery.pending()));

                if (count <= 0) {
                    break;
                }

                if (!this.oversized) {
                    if (this.messageBuffer.size() + count
                            > MAX_MESSAGE_SIZE) {
                        this.oversized = true;
                        this.messageBuffer.reset();
                    } else {
                        this.messageBuffer.write(chunk, 0, count);
                    }
                }
            }

            if (delivery.isPartial() && !delivery.isAborted()) {
                return;
            }

            try {
                if (delivery.isAborted()) {
                    rejectedMessages++;
                } else if (this.oversized) {
                    rejectedMessages++;
                } else {
                    this.processMessage(
                            this.messageBuffer.toByteArray());
                }

                if (!delivery.isAborted()) {
                    delivery.disposition(Accepted.getInstance());
                }

                delivery.settle();
                receiver.advance();
                receiver.flow(1);

            } finally {
                this.messageBuffer.reset();
                this.oversized = false;
            }
        }

        private void processMessage(byte[] raw) {
            ZaptecMessageDecoder.Observation observation;

            try {
                var message = Proton.message();
                message.decode(raw, 0, raw.length);

                var body = message.getBody();

                if (body instanceof Data data) {
                    observation = decodeBinary(data.getValue());

                } else if (body instanceof AmqpValue value) {
                    if (value.getValue() instanceof String text) {
                        observation =
                                ZaptecMessageDecoder.decode(text);
                    } else if (value.getValue()
                            instanceof Binary binary) {
                        observation = decodeBinary(binary);
                    } else {
                        throw new IllegalArgumentException(
                                "Unsupported AMQP value");
                    }

                } else {
                    throw new IllegalArgumentException(
                            "Unsupported AMQP body");
                }

            } catch (RuntimeException e) {
                rejectedMessages++;
                LOG.debug(
                        "Zaptec AMQP message rejected: {}",
                        e.getClass().getSimpleName());
                return;
            }

            if (!chargerId.equalsIgnoreCase(
                    observation.chargerId())) {
                return;
            }

            observationConsumer.accept(observation);
            lastMessageReceivedAt = System.currentTimeMillis();
            receivedMessages++;
        }

        private ZaptecMessageDecoder.Observation decodeBinary(
                Binary binary) {

            int offset = binary.getArrayOffset();

            return ZaptecMessageDecoder.decode(
                    Arrays.copyOfRange(
                            binary.getArray(),
                            offset,
                            offset + binary.getLength()));
        }

        private void failConnection() {
            final boolean wasConnected = this.connected;
            final boolean alreadyFailed = this.failed;

            this.connected = false;
            this.failed = true;

            if (running) {
                status = Status.RECONNECTING;

                if (!alreadyFailed) {
                    if (wasConnected) {
                        LOG.warn(
                                "Zaptec AMQP connection lost; reconnect pending");
                    } else {
                        LOG.debug(
                                "Zaptec AMQP connection attempt interrupted");
                    }
                }
            }
        }

        @Override
        public void onTransportError(Event event) {
            LOG.debug("Zaptec AMQP transport error");

            this.failConnection();
        }

        @Override
        public void onTransportClosed(Event event) {
            LOG.trace("Zaptec AMQP transport closed");
            this.failConnection();
        }

        @Override
        public void onConnectionRemoteClose(Event event) {
            this.failConnection();
        }

        @Override
        public void onSessionRemoteClose(Event event) {
            this.failConnection();
        }

        @Override
        public void onLinkRemoteClose(Event event) {
            this.failConnection();
        }

        @Override
        public void onLinkRemoteDetach(Event event) {
            this.failConnection();
        }
    }
}

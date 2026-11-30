package com.variocube.vcmp;

import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.socket.*;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;

import static com.variocube.vcmp.ObjectMapperHolder.createObjectMapper;
import static org.springframework.util.StringUtils.hasText;

@Slf4j
public final class VcmpHandler implements WebSocketHandler {

    /** Writes every outgoing payload. Knows the primary type ids only, see {@link #messageReader}. */
    private final ObjectMapper objectMapper;

    /**
     * Reads incoming messages. A copy of {@link #objectMapper} that also knows the listeners' aliases. Jackson
     * writes the id of the <em>first</em> named type it finds for a class, so aliases registered on the writing
     * mapper could make outgoing frames carry an alias instead of the primary id.
     */
    private final ObjectMapper messageReader;

    private final Object target;
    private final HashMap<Class<?>, Method> listeners;

    private final ConcurrentHashMap<String, VcmpSession> sessions = new ConcurrentHashMap<>();

    @Getter
    @Setter
    private Runnable disconnectHandler;

    /**
     * Optional semaphore bounding how many connect handlers run concurrently. Connect handlers
     * typically perform several DB operations; on a server, a fleet-wide reconnect storm would
     * otherwise exhaust the DB pool (variocube/center#427). Shared across all handlers of an
     * application so the bound covers all endpoints competing for the same resources.
     */
    @Setter
    private Semaphore connectThrottle;

    /** Server: authenticates the sessions of an endpoint that requires authentication; {@code null} otherwise. */
    private ServerAuthenticator serverAuthenticator;

    /** Client: authenticates the sessions of a client with a credential; {@code null} otherwise. */
    private ClientAuthenticator clientAuthenticator;

    /**
     * The session attribute under which a handshake interceptor stores the endpoint path's URI template variables,
     * passed to a {@link VcmpHandshakeAuthenticator} as {@link VcmpHandshake#pathVariables()}.
     */
    public static final String PATH_VARIABLES_ATTRIBUTE = VcmpHandler.class.getName() + ".pathVariables";

    public VcmpHandler(Object target) {

        this.target = target;

        objectMapper = createObjectMapper();

        this.listeners = findListeners(target);
        this.listeners.keySet().forEach(objectMapper::registerSubtypes);
        this.messageReader = objectMapper.copy();
        registerAliases(this.listeners, messageReader);
    }

    /**
     * Server: requires every session to authenticate (session authentication, {@code AUT}) with the target's
     * {@link VcmpAuthenticator}, or its {@link VcmpHandshakeAuthenticator}, within the given timeout.
     *
     * @throws IllegalStateException if the target has no valid {@link VcmpAuthenticator}.
     */
    public void requireAuthentication(Duration authTimeout) {
        this.serverAuthenticator = new ServerAuthenticator(this, target, authTimeout, objectMapper);
    }

    /** Server: the authenticator of an endpoint requiring authentication, or {@code null}. For tests. */
    ServerAuthenticator getServerAuthenticator() {
        return serverAuthenticator;
    }

    /** Server: whether the endpoint has a {@link VcmpHandshakeAuthenticator}, which needs the path variables. */
    public boolean hasHandshakeAuthenticator() {
        return serverAuthenticator != null && serverAuthenticator.hasHandshakeAuthenticator();
    }

    /**
     * Whether the target declares a {@link VcmpAuthenticator} or {@link VcmpHandshakeAuthenticator}. Such a target
     * must {@link #requireAuthentication require authentication}, or it would silently accept any session.
     */
    public boolean declaresAuthenticator() {
        val targetClass = ClassUtils.getTargetClass(target);
        return ServerAuthenticator.findAnnotatedMethod(targetClass, VcmpAuthenticator.class) != null
                || ServerAuthenticator.findAnnotatedMethod(targetClass, VcmpHandshakeAuthenticator.class) != null;
    }

    /** Client: authenticates every session with {@code AUT} before it is reported connected. */
    public void setClientAuthentication(VcmpClientAuthentication clientAuthentication) {
        this.clientAuthenticator = clientAuthentication != null
                ? new ClientAuthenticator(this, clientAuthentication, objectMapper)
                : null;
    }

    /**
     * Client: re-authenticates the current session with a fresh credential; see
     * {@code VcmpConnectionManager.reauthenticate()}. Completes with {@code null} without a client authentication
     * (not started).
     */
    public CompletableFuture<Map<String, Object>> reauthenticate() {
        val authenticator = this.clientAuthenticator;
        return authenticator != null ? authenticator.reauthenticate() : CompletableFuture.completedFuture(null);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        log.info("WebSocket session opened: {}", session.getId());

        VcmpSession vcmpSession = new VcmpSession(session, this);
        sessions.put(session.getId(), vcmpSession);

        if (serverAuthenticator != null) {
            // The connected hook fires only once the session is authenticated: by its handshake right away (transition
            // mode), else after a successful AUT.
            if (serverAuthenticator.sessionOpened(vcmpSession, handshakeOf(session))) {
                Executor.getExecutor().submit(() -> runThrottled(() -> invokeConnected(vcmpSession)));
            }
            return;
        }
        if (clientAuthenticator != null) {
            clientAuthenticator.sessionOpened(vcmpSession);
            return;
        }
        vcmpSession.getAuthentication().markConnectedWithoutAuthentication();
        Executor.getExecutor().submit(() -> runThrottled(() -> invokeConnected(vcmpSession)));
    }

    @SuppressWarnings("unchecked")
    private static VcmpHandshake handshakeOf(WebSocketSession session) {
        val pathVariables = session.getAttributes().get(PATH_VARIABLES_ATTRIBUTE);
        return new VcmpHandshake(session.getUri(), session.getHandshakeHeaders(),
                pathVariables instanceof Map<?, ?> map ? Map.copyOf((Map<String, String>) map) : Map.of(),
                session.getPrincipal());
    }

    /** Runs connect-time work under the connect throttle, if any. */
    void runThrottled(Runnable runnable) {
        val throttle = this.connectThrottle;
        if (throttle != null) {
            throttle.acquireUninterruptibly();
        }
        try {
            runnable.run();
        }
        finally {
            if (throttle != null) {
                throttle.release();
            }
        }
    }

    void invokeConnected(VcmpSession vcmpSession) {
        try {
            MethodAnnotationUtils.invokeMethodWithAnnotation(this.target, VcmpSessionConnected.class, vcmpSession);
        }
        catch (Exception e) {
            log.error("Could not invoke connect handler", e);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) {
        log.info("WebSocket session {} closed: {}", session.getId(), closeStatus);
        val vcmpSession = sessions.remove(session.getId());
        if (vcmpSession != null && clientAuthenticator != null) {
            // A pending AUT (first or re-authentication) is never answered now: end it with 503 at once.
            clientAuthenticator.sessionClosed(vcmpSession);
        }
        if (vcmpSession != null) {
            // Notify senders and chained ACKs that their callbacks will never be acknowledged.
            // Handled asynchronously like every other handler dispatch: a chained NAK sends a
            // frame on another session (blocking socket I/O behind the send lock), and consumer
            // NAK handlers may block arbitrarily - neither may hold the container's I/O thread.
            Executor.getExecutor().submit(vcmpSession::failPendingCallbacks);
        }
        // Only sessions that were connected in the application's sense: one that never authenticated was never
        // reported connected, so the application has nothing to unregister.
        if (vcmpSession == null || vcmpSession.getAuthentication().isConnected()) {
            try {
                MethodAnnotationUtils.invokeMethodWithAnnotation(this.target, VcmpSessionDisconnected.class,
                        vcmpSession);
            }
            catch (Exception e) {
                log.error("Could not invoke disconnect handler", e);
            }
        }

        // Call disconnect handler
        if (disconnectHandler != null) {
            disconnectHandler.run();
        }
    }

    @Override
    public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
        if (log.isTraceEnabled()) {
            // Only the length: the message may be (part of) an AUT frame, whose payload is a credential.
            log.trace("Handling {} of {} bytes", message.getClass().getSimpleName(), message.getPayloadLength());
        }

        VcmpSession vcmpSession = getSession(session);
        if (vcmpSession != null) {
            if (message instanceof TextMessage textMessage) {
                handleTextMessage(vcmpSession, textMessage);
            }
            else if (message instanceof BinaryMessage) {
                if (serverAuthenticator != null && !vcmpSession.getAuthentication().admitsMessagesAfterCommit()) {
                    // Before authentication only HBT and AUT are accepted; a binary message is neither.
                    vcmpSession.closeForPolicyViolation(ServerAuthenticator.REASON_REQUIRED);
                    return;
                }
                log.warn("Received binary message. This is unsupported.");
            }
            else if (message instanceof PongMessage) {
                // RFC 6455 §5.5.3: an unsolicited pong is a legitimate unidirectional heartbeat. We never send pings,
                // so every pong is one; it is not a VCMP heartbeat (HBT) and is deliberately not counted as one.
                log.debug("Received unsolicited pong frame");
            }
            else {
                throw new IllegalStateException("Unexpected WebSocket message type: " + message);
            }
        }
        else {
            log.error("Could not find VcmpSession for WebSocketSession: {}", session);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        // Transport errors are typically benign client disconnects (closed tab, dropped wifi,
        // proxy timeout). Log at WARN with the throwable so the cause is visible when it
        // matters, without paging on what is usually a normal lifecycle event.
        log.warn("Transport error in session {}", session.getId(), exception);
        if (session.isOpen()) {
            session.close();
        }
    }

    private void handleTextMessage(VcmpSession session, TextMessage textMessage) {
        if (textMessage.isLast()) {
            String payload = session.getMessageBuffer().flush(textMessage.getPayload());
            handlePayload(session, payload);
        }
        else {
            session.getMessageBuffer().append(textMessage.getPayload());
        }
    }

    private void handlePayload(VcmpSession session, String payload) {
        VcmpFrame frame;
        try {
            frame = VcmpFrame.parse(payload);
        }
        catch (RuntimeException e) {
            if (serverAuthenticator != null && !session.getAuthentication().admitsMessagesAfterCommit()) {
                session.closeForPolicyViolation(ServerAuthenticator.REASON_REQUIRED);
                return;
            }
            throw e;
        }

        // Decided here, on the receiving thread, so that the authentication rules see the frames in their order.
        if (frame.getType() == VcmpFrame.Type.AUT) {
            if (serverAuthenticator != null) {
                serverAuthenticator.handleAut(session, frame);
            }
            else {
                log.info("Received AUT in session {}, which does not use authentication.", session.getId());
                Executor.getExecutor().submit(() -> nak(session, frame.getId(), ServerAuthenticator.problem(
                        HttpStatus.BAD_REQUEST, "Authentication not supported",
                        "This endpoint does not use session authentication.")));
            }
            return;
        }
        if (serverAuthenticator != null && frame.getType() != VcmpFrame.Type.HBT
                && !session.getAuthentication().admitsMessagesAfterCommit()) {
            // Before authentication, only HBT and AUT are accepted.
            session.closeForPolicyViolation(ServerAuthenticator.REASON_REQUIRED);
            return;
        }
        if (clientAuthenticator != null && session.isAuthenticationFrame(frame.getId())) {
            // The answer to our AUT: settled here, in order (see VcmpSession#isAuthenticationFrame). Its handlers
            // only change the session's state and hand everything else to the worker pool.
            if (frame.getType() == VcmpFrame.Type.ACK) {
                session.notifyAck(frame.getId(), frame.getPayload());
                return;
            }
            if (frame.getType() == VcmpFrame.Type.NAK) {
                session.notifyNak(frame.getId(), parseProblemDetail(frame.getPayload()));
                return;
            }
        }

        // Handle it asynchronously from here,
        // so that a handler cannot block the receiver thread.
        Executor.getExecutor().submit(() -> {
            switch (frame.getType()) {
                case ACK:
                    log.debug("Received ACK for {}.", frame.getId());
                    session.notifyAck(frame.getId(), frame.getPayload());
                    break;
                case NAK:
                    log.debug("Received NAK for {}.", frame.getId());
                    session.notifyNak(frame.getId(), parseProblemDetail(frame.getPayload()));
                    break;
                case MSG:
                    handleMessagePayload(session, frame.getId(), frame.getPayload());
                    break;
                case HBT:
                    session.handleHeartbeatReceived(frame);
                    break;
                case AUT:
                    // Handled above, never dispatched.
                    break;
            }
        });
    }

    private void handleMessagePayload(VcmpSession session, String messageId, String messagePayload) {
        try {
            if (log.isTraceEnabled()) {
                log.trace("Handling message: {}", messageId);
            }
            VcmpMessage message = messageReader.readValue(messagePayload, VcmpMessage.class);
            Object returnValue = invokeListener(session, message);

            VcmpCallback<?> callback = Optional.ofNullable(returnValue)
                    .filter(VcmpCallback.class::isInstance)
                    .map(VcmpCallback.class::cast)
                    .orElse(null);

            CompletableFuture<?> completableFuture = Optional.ofNullable(returnValue)
                    .filter(CompletableFuture.class::isInstance)
                    .map(CompletableFuture.class::cast)
                    .orElse(null);

            if (callback != null) {
                callback.onAck(result -> ack(session, messageId, result));
                callback.onNak(error -> nak(session, messageId, error));
            }
            else if (completableFuture != null) {
                completableFuture.thenAccept(result -> ack(session, messageId, result))
                        .exceptionally(error -> {
                            nakFailure(session, messageId, error);
                            return null;
                        });
            }
            else {
                // No callback provided. That means the listener succeeded synchronously.
                ack(session, messageId, returnValue);
            }
        }
        catch (InvocationTargetException ex) {
            nakFailure(session, messageId, ex.getCause());
        }
        catch (Exception ex) {
            nakFailure(session, messageId, ex);
        }
    }

    /**
     * NAKs a message whose handling failed. A failure the listener chose deliberately (see
     * {@link #resolveDeliberateStatus}) is a rejection, not an incident: one log line, no stack
     * trace, so a deliberate 404 does not read like a crash in this side's log either. Anything
     * else is logged as the error it is, stack trace included.
     */
    private void nakFailure(VcmpSession session, String messageId, Throwable error) {
        // A dependent stage sees an async failure wrapped in a CompletionException, and a sync
        // listener joining a failed future throws one; map the listener's own exception either way.
        val cause = unwrap(error);
        val deliberate = resolveDeliberateStatus(cause);
        if (deliberate != null) {
            log.info("Listener rejected message {} with status {}: {}", messageId, deliberate.getStatus(),
                    deliberate.getDetail());
            nak(session, messageId, deliberate);
        }
        else {
            log.error("Handling message {} failed. Sending NAK.", messageId, cause);
            nak(session, messageId, unclassifiedProblemDetail(cause));
        }
    }

    void nak(VcmpSession session, String messageId, ProblemDetail problemDetail) {
        if (session.isOpen()) {
            if (log.isTraceEnabled()) {
                log.trace("Sending NAK for message {} with error {}", messageId, problemDetail);
            }
            try {
                // Never leak the local marker over the wire: a chained NAK may carry a ProblemDetail
                // that failed locally on this side (e.g. a relay forwarding while disconnected).
                val wireProblemDetail = LocalConnectionProblem.stripForWire(problemDetail);
                val payload = wireProblemDetail != null ? objectMapper.writeValueAsString(wireProblemDetail) : null;
                session.sendFrame(VcmpFrame.createNak(messageId, payload));
            }
            catch (IOException e) {
                log.error("Error sending NAK", e);
            }
        }
    }

    void ack(VcmpSession session, String messageId, Object result) {
        if (session.isOpen()) {
            if (log.isTraceEnabled()) {
                log.trace("Sending ACK for message: {}", messageId);
            }
            try {
                // Never leak the local-connection marker over the wire — symmetric with nak(): a relay-style
                // listener may return a locally-failed ProblemDetail as its ACK result.
                val wireResult = result instanceof ProblemDetail problemDetail
                        ? LocalConnectionProblem.stripForWire(problemDetail)
                        : result;
                val payload = wireResult != null ? objectMapper.writeValueAsString(wireResult) : null;
                session.sendFrame(VcmpFrame.createAck(messageId, payload));
            }
            catch (IOException e) {
                log.error("Error sending ACK", e);
            }
        }
    }

    private Object invokeListener(VcmpSession session, VcmpMessage message) throws InvocationTargetException, IllegalAccessException {
        Method listener = this.listeners.get(message.getClass());
        if (listener == null) {
            throw new IllegalStateException("Could not find listener for " + message.getClass().getSimpleName());
        }
        Parameter[] parameters = listener.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Class<?> type = parameters[i].getType();
            if (type.isAssignableFrom(message.getClass())) {
                args[i] = message;
            }
            else if (type.isAssignableFrom(VcmpSession.class)) {
                args[i] = session;
            }
            else if (type.isAssignableFrom(String.class)) {
                args[i] = session.getUsername();
            }
        }
        return listener.invoke(target, args);
    }


    @Override
    public boolean supportsPartialMessages() {
        return true;
    }

    /**
     * Registers each listener's aliases as additional type ids of its message class. Fails with an
     * {@link IllegalStateException} on a blank alias or an id used twice (by two classes, or as alias and
     * primary id): two classes for one id would silently route frames to the wrong listener.
     */
    private static void registerAliases(HashMap<Class<?>, Method> listeners, ObjectMapper mapper) {
        val idOwners = new HashMap<String, Class<?>>();
        listeners.keySet().forEach(type -> idOwners.put(primaryTypeId(type), type));
        listeners.forEach((type, method) -> {
            for (String alias : method.getAnnotation(VcmpListener.class).aliases()) {
                if (!hasText(alias)) {
                    throw new IllegalStateException("Blank alias on @VcmpListener " + method.getName());
                }
                val owner = idOwners.putIfAbsent(alias, type);
                if (owner != null) {
                    throw new IllegalStateException("Alias `" + alias + "` of @VcmpListener " + method.getName()
                            + " is already the type id or alias of " + owner.getSimpleName());
                }
                mapper.registerSubtypes(new NamedType(type, alias));
            }
            // Jackson keeps only the names registered explicitly once a class has one, so the primary id has to
            // be registered by name too.
            if (method.getAnnotation(VcmpListener.class).aliases().length > 0) {
                mapper.registerSubtypes(new NamedType(type, primaryTypeId(type)));
            }
        });
    }

    /** The type id Jackson uses for the class: its {@code @JsonTypeName}, else the unqualified class name. */
    private static String primaryTypeId(Class<?> type) {
        val typeName = type.getAnnotation(JsonTypeName.class);
        if (typeName != null && !typeName.value().isEmpty()) {
            return typeName.value();
        }
        return type.getName().substring(type.getName().lastIndexOf('.') + 1);
    }

    private static HashMap<Class<?>, Method> findListeners(Object target) {
        Class<?> targetClass = ClassUtils.getTargetClass(target);
        log.info("Detecting listeners on {}", targetClass.getSimpleName());
        HashMap<Class<?>, Method> listeners = new HashMap<>();
        for (Method method : targetClass.getMethods()) {
            if (method.getAnnotation(VcmpListener.class) != null) {
                Optional<Class<?>> messageType = Stream.of(method.getParameters())
                        .filter(parameter -> VcmpMessage.class.isAssignableFrom(parameter.getType()))
                        .findFirst()
                        .map(Parameter::getType);

                if (messageType.isPresent()) {
                    val aliases = method.getAnnotation(VcmpListener.class).aliases();
                    log.info(" - `{}`{} handled by `{}`", messageType.get().getSimpleName(),
                            aliases.length > 0 ? " (also `" + String.join("`, `", aliases) + "`)" : "",
                            method.getName());
                    listeners.put(messageType.get(), method);
                }
                else {
                    log.error("Could not detect message type on @VcmpListener {}#{}", targetClass.getSimpleName(), method.getName());
                }
            }
        }
        return listeners;
    }

    private VcmpSession getSession(WebSocketSession webSocketSession) {
        return this.sessions.get(webSocketSession.getId());
    }

    String serializeMessage(VcmpMessage message) throws JsonProcessingException {
        return objectMapper.writeValueAsString(message);
    }

    static ProblemDetail createProblemDetail(Throwable throwable) {
        val deliberate = resolveDeliberateStatus(throwable);
        return deliberate != null ? deliberate : unclassifiedProblemDetail(throwable);
    }

    private static ProblemDetail unclassifiedProblemDetail(Throwable throwable) {
        val problemDetail = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, throwable.getMessage());
        problemDetail.setTitle("Message handling failed");
        // Deliberately NOT marked as a local connection problem: this fallback also covers
        // deterministic local failures (e.g. a message that cannot be serialized) and outbound
        // listener-failure NAKs — neither is a retryable transport condition. Call sites that
        // represent transient connection-level failures mark the result themselves.
        return problemDetail;
    }

    /**
     * The status a listener chose deliberately, or null for an unclassified failure: an
     * {@link ErrorResponseException} carries its ProblemDetail; an exception whose class is annotated
     * with {@link ResponseStatus} (found through meta-annotations and superclasses) maps to that code,
     * with the annotation's reason or the exception's message as detail. Only the exception itself is
     * examined: unlike Spring MVC's resolver, its causes are not searched, so an annotated exception
     * buried in a generic wrapper cannot hijack the status. The future wrappers are stripped by
     * {@link #unwrap} beforehand.
     */
    static ProblemDetail resolveDeliberateStatus(Throwable throwable) {
        if (throwable instanceof ErrorResponseException errorResponseException) {
            return errorResponseException.getBody();
        }
        val responseStatus = AnnotatedElementUtils.findMergedAnnotation(throwable.getClass(), ResponseStatus.class);
        if (responseStatus != null) {
            val detail = hasText(responseStatus.reason()) ? responseStatus.reason() : throwable.getMessage();
            return ProblemDetail.forStatusAndDetail(responseStatus.code(), detail);
        }
        return null;
    }

    /**
     * Strips the future-machinery wrappers (an async completion, or a sync {@code join()}) so the
     * listener's own exception is what gets mapped.
     */
    static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    ProblemDetail parseProblemDetail(String payload) {
        if (!hasText(payload)) {
            return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Message handling failed.");
        }
        try {
			val problemDetail = Optional.ofNullable(objectMapper.readValue(payload, ProblemDetail.class))
					.orElseGet(() -> ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
							"Message handling failed."));
            // Never trust a peer-sent marker: a ProblemDetail that crossed the wire is by definition
            // not local, and an older or misbehaving peer must not be able to forge it.
            LocalConnectionProblem.unmark(problemDetail);
            return problemDetail;
        } catch (JsonProcessingException e) {
            log.warn("Failed to parse ProblemDetail from payload: {}", payload, e);
            return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to parse ProblemDetail");
        }
    }

}

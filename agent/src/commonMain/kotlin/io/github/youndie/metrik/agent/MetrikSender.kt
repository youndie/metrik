package io.github.youndie.metrik.agent

import io.github.youndie.metrik.wire.DEFAULT_INGEST_PORT
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ConnectedDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.io.Buffer

/** Куда агент отправляет пакеты. Отдельный интерфейс — чтобы тесты не открывали сокет. */
public interface MetrikSender {
    public suspend fun send(packet: String)

    public fun close()
}

/**
 * UDP-отправка. Fire-and-forget: ответа нет, ретраев нет, ожидания нет.
 *
 * Сокет пересоздаётся после ошибки — контейнер с metrik мог переехать, и DNS-имя резолвится заново.
 * Любая ошибка проглатывается и считается вызывающим: молчание metrik не должно превращаться
 * в проблему целевого сервиса.
 */
@OptIn(DelicateCoroutinesApi::class)
public class UdpSender(
    endpoint: String,
) : MetrikSender {
    private val host: String = endpoint.substringBeforeLast(':')
    private val port: Int = endpoint.substringAfterLast(':', "").toIntOrNull() ?: DEFAULT_INGEST_PORT

    // Собственный поток под select()-цикл, а не воркер Dispatchers.Default.
    // Иначе селектор занимает воркер намертво: на машине с двумя ядрами двух селекторов
    // достаточно, чтобы в пуле не осталось никого, кто возобновит корутину по таймеру —
    // delay перестаёт срабатывать во всём процессе. Для агента это вдвойне неприемлемо:
    // он обязан не влиять на сервис, в который встроен.
    private val selector = SelectorManager(newSingleThreadContext("metrik-agent-udp"))
    private var socket: ConnectedDatagramSocket? = null

    override suspend fun send(packet: String) {
        val bytes = packet.encodeToByteArray()

        try {
            val active = socket ?: connect().also { socket = it }
            active.send(Datagram(Buffer().also { it.write(bytes) }, active.remoteAddress))
        } catch (cause: Throwable) {
            closeSocket()
            throw cause
        }
    }

    @Suppress(
        "ktlint:kapkan:swallowed-failure",
        "закрытие уже уходящего селектора: сообщить о нём некому и делать с ним нечего",
    )
    override fun close() {
        closeSocket()
        val _ = runCatching { selector.close() }
    }

    // Имя разрешается здесь, а не в конструкторе: сокет пересоздаётся после ошибки, и переехавший
    // под metrik должен подхватываться новым адресом, а не старым закешированным.
    private suspend fun connect(): ConnectedDatagramSocket =
        aSocket(selector).udp().connect(InetSocketAddress(resolveHost(host), port))

    @Suppress(
        "ktlint:kapkan:swallowed-failure",
        "вызывается в том числе из catch: отказ закрытия не должен вытеснить ошибку, ради которой сюда пришли",
    )
    private fun closeSocket() {
        val _ = runCatching { socket?.close() }
        socket = null
    }
}

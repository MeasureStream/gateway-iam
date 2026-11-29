package measuremanager.gatewaytest

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import jakarta.servlet.Filter
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringBootConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * Un caricamento multipart deve arrivare al servizio a valle byte per byte.
 *
 * Il gateway MVC inoltra il corpo copiando lo stream della richiesta. Se prima qualcuno fa
 * interpretare il multipart al contenitore, lo stream e' gia' stato letto: a valle arriva una
 * richiesta vuota e il caricamento finisce in un 500. Il caso reale, il 29 novembre 2026:
 * `POST /API/dcc/external` con il PDF di un certificato esterno. Per questo nel gateway
 * `spring.servlet.multipart.enabled` e' false: il gateway non legge i caricamenti, li inoltra.
 *
 * Il contesto carica la configurazione vera del profilo della Pi, senza la sicurezza e con una
 * sola rotta verso un servizio finto che registra cio' che riceve; un filtro rifa' la lettura dei
 * parametri che in esercizio fa TokenRelay.
 */
@SpringBootTest(classes = [MultipartProxyTest.ProxyOnly::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("raspberrypi")
class MultipartProxyTest {
	@SpringBootConfiguration
	@EnableAutoConfiguration(
		excludeName = [
			"org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.oauth2.client.servlet.OAuth2ClientAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.oauth2.server.servlet.OAuth2AuthorizationServerAutoConfiguration",
			"org.springframework.boot.autoconfigure.security.oauth2.server.servlet.OAuth2AuthorizationServerJwtAutoConfiguration",
			"org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration",
		],
	)
	class ProxyOnly {
		/**
		 * Come TokenRelay, che e' su ogni rotta delle API: per scegliere gli scope il gestore dei
		 * client OAuth2 di Spring Security legge il parametro `scope` della richiesta
		 * (`DefaultOAuth2AuthorizedClientManager.DefaultContextAttributesMapper`). Il gateway non
		 * interpreta il multipart delle rotte (`GatewayMvcMultipartResolver`), ma quella lettura
		 * lo faceva interpretare a Tomcat, finche' il multipart era acceso: a valle arrivavano 0
		 * byte su 433 338.
		 */
		@Bean
		fun readsScopeLikeTokenRelay() =
			Filter { request, response, chain ->
				request.getParameter("scope")
				chain.doFilter(request, response)
			}
	}

	/** Cio' che il servizio a valle ha ricevuto. */
	data class Received(val uri: String, val contentType: String?, val body: ByteArray)

	@LocalServerPort
	private var port: Int = 0

	@Test
	fun `un PDF caricato arriva intero al servizio a valle`() {
		val pdf = Random(7).nextBytes(433_000) // quanto il certificato che dava 500
		val boundary = "----geckoformboundary4b23bbd3bedafce171ad702cf4ba855d"
		val body = multipart(boundary, pdf, "referenceId" to "4")

		val response =
			HttpClient.newHttpClient().send(
				HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/API/dcc/external"))
					.header("Content-Type", "multipart/form-data; boundary=$boundary")
					.POST(HttpRequest.BodyPublishers.ofByteArray(body))
					.build(),
				HttpResponse.BodyHandlers.ofString(),
			)

		assertEquals(200, response.statusCode(), response.body())
		val received = assertNotNull(RECEIVED.get(), "il servizio a valle non ha ricevuto nulla")
		assertContentEquals(body, received.body, "il corpo deve arrivare identico, con il file e i campi")
		// Il gateway riscrive l'intestazione (toglie gli spazi, aggiunge il charset): conta il boundary.
		assertTrue(received.contentType.orEmpty().startsWith("multipart/form-data"), received.contentType)
		assertTrue(received.contentType.orEmpty().contains("boundary=$boundary"), received.contentType)
		// I campi del modulo restano nel corpo: non devono finire nella query.
		assertEquals("/API/dcc/external", received.uri)
	}

	private fun multipart(boundary: String, file: ByteArray, vararg fields: Pair<String, String>): ByteArray {
		val out = java.io.ByteArrayOutputStream()
		fun line(text: String) = out.write("$text\r\n".toByteArray())
		line("--$boundary")
		line("Content-Disposition: form-data; name=\"file\"; filename=\"certificato.pdf\"")
		line("Content-Type: application/pdf")
		line("")
		out.write(file)
		line("")
		fields.forEach { (name, value) ->
			line("--$boundary")
			line("Content-Disposition: form-data; name=\"$name\"")
			line("")
			line(value)
		}
		line("--$boundary--")
		return out.toByteArray()
	}

	companion object {
		private val RECEIVED = AtomicReference<Received?>()

		private val backend: HttpServer =
			HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
				createContext("/") { exchange ->
					val body = exchange.requestBody.readAllBytes()
					RECEIVED.set(Received(exchange.requestURI.toString(), exchange.requestHeaders.getFirst("Content-Type"), body))
					val reply = """{"received":${body.size}}""".toByteArray()
					exchange.responseHeaders.add("Content-Type", "application/json")
					exchange.sendResponseHeaders(200, reply.size.toLong())
					exchange.responseBody.use { it.write(reply) }
				}
				start()
			}

		/** Una sola rotta, verso il servizio finto: sostituisce l'intera lista del profilo. */
		@JvmStatic
		@DynamicPropertySource
		fun routes(registry: DynamicPropertyRegistry) {
			registry.add("spring.cloud.gateway.mvc.routes[0].id") { "metrology-service-dcc" }
			registry.add("spring.cloud.gateway.mvc.routes[0].uri") { "http://127.0.0.1:${backend.address.port}" }
			registry.add("spring.cloud.gateway.mvc.routes[0].predicates[0]") { "Path=/API/dcc/**" }
		}

		@JvmStatic
		@AfterAll
		fun stopBackend() = backend.stop(0)
	}
}

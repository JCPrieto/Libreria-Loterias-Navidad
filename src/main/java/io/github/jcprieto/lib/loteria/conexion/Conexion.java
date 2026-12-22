package io.github.jcprieto.lib.loteria.conexion;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.*;
import feign.codec.Decoder;
import feign.okhttp.OkHttpClient;
import io.github.jcprieto.lib.loteria.converter.PremioConverter;
import io.github.jcprieto.lib.loteria.converter.ResumenNavidadConverter;
import io.github.jcprieto.lib.loteria.converter.ResumenNinoConverter;
import io.github.jcprieto.lib.loteria.converter.SorteoResponseConverterUtils;
import io.github.jcprieto.lib.loteria.enumeradores.EstadoSorteo;
import io.github.jcprieto.lib.loteria.enumeradores.Sorteo;
import io.github.jcprieto.lib.loteria.excepciones.PremioDecimoNoDisponibleException;
import io.github.jcprieto.lib.loteria.model.Premio;
import io.github.jcprieto.lib.loteria.model.json.navidad.PremioDecimoResponse;
import io.github.jcprieto.lib.loteria.model.json.navidad.SorteoConEscrutinioResponse;
import io.github.jcprieto.lib.loteria.model.json.navidad.SorteoNavidadResponse;
import io.github.jcprieto.lib.loteria.model.navidad.ResumenNavidad;
import io.github.jcprieto.lib.loteria.model.nino.ResumenNino;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Created by juanky on 20/03/15.
 */
public class Conexion {

    private static final Logger LOG = LoggerFactory.getLogger(Conexion.class);
    private static final String BASE_URL_SORTEOS = "https://www.loteriasyapuestas.es";
    private static final String BUSCADOR = "/servicios/buscadorSorteos";
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 10_000;
    private static final Retryer DEFAULT_RETRYER = new DefaultRetryer(200, TimeUnit.SECONDS.toMillis(1), 2);
    private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String LOTERIAS_USER_AGENT = "PostmanRuntime/7.51.0";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final LoteriaResultadosApi resultadosApi;
    private final InMemoryCookieJar cookieJar;
    private final String cmsCookie;
    private final okhttp3.OkHttpClient rawClient;
    private final AtomicBoolean loteriasWarmup = new AtomicBoolean(false);
    private final EnumMap<Sorteo, PremioDecimoCache> premioCache = new EnumMap<>(Sorteo.class);

    public Conexion() {
        this(DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_RETRYER);
    }

    public Conexion(int connectTimeoutMillis, int readTimeoutMillis, Retryer retryer) {
        this(new okhttp3.OkHttpClient(), connectTimeoutMillis, readTimeoutMillis, retryer, null);
    }

    public Conexion(okhttp3.OkHttpClient okHttpClient) {
        this(okHttpClient, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_RETRYER, null);
    }

    public Conexion(String cmsCookie) {
        this(new okhttp3.OkHttpClient(), DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_RETRYER,
                cmsCookie);
    }

    public Conexion(okhttp3.OkHttpClient okHttpClient, int connectTimeoutMillis, int readTimeoutMillis, Retryer retryer) {
        this(okHttpClient, connectTimeoutMillis, readTimeoutMillis, retryer, null);
    }

    public Conexion(okhttp3.OkHttpClient okHttpClient, int connectTimeoutMillis, int readTimeoutMillis, Retryer retryer,
                    String cmsCookie) {
        okhttp3.OkHttpClient client = okHttpClient == null ? new okhttp3.OkHttpClient() : okHttpClient;
        InMemoryCookieJar jar = null;
        if (client.cookieJar() == CookieJar.NO_COOKIES) {
            jar = new InMemoryCookieJar();
            client = client.newBuilder().cookieJar(jar).build();
        }
        cookieJar = jar;
        this.rawClient = client;
        this.cmsCookie = cmsCookie;
        Feign.Builder baseBuilder = Feign.builder()
                .client(new OkHttpClient(this.rawClient))
                .decoder(new PrefixedJsonDecoder())
                .options(new feign.Request.Options(connectTimeoutMillis, TimeUnit.MILLISECONDS, readTimeoutMillis,
                        TimeUnit.MILLISECONDS, true))
                .retryer(retryer == null ? DEFAULT_RETRYER : retryer);
        this.resultadosApi = baseBuilder
                .requestInterceptor(loteriasHeaders())
                .target(LoteriaResultadosApi.class, BASE_URL_SORTEOS);
    }

    private static LocalDate getFechaSorteo(Sorteo sorteo, LocalDate hoy) {
        LocalDate fecha = sorteo == Sorteo.NINO
                ? LocalDate.of(hoy.getYear(), Month.JANUARY, 6)
                : LocalDate.of(hoy.getYear(), Month.DECEMBER, 22);
        return hoy.isBefore(fecha) ? fecha.minusYears(1) : fecha;
    }

    private RequestInterceptor loteriasHeaders() {
        return template -> {
            template.header("User-Agent", LOTERIAS_USER_AGENT);
            template.header("Accept", "*/*");
            template.header("Cache-Control", "no-cache");
            template.header("Accept-Language", "es-ES,es;q=0.9");
            template.header("Referer", "https://www.loteriasyapuestas.es/");
            template.header("Origin", BASE_URL_SORTEOS);
            String cookie = getCmsCookieHeader();
            if (cookie != null) {
                template.header("Cookie", cookie);
            }
        };
    }

    private String getCmsCookieHeader() {
        if (cmsCookie != null && !cmsCookie.isBlank()) {
            return normalizeCmsCookie(cmsCookie);
        }
        if (cookieJar == null) {
            return null;
        }
        return cookieJar.getCookieHeader();
    }

    private static <T> T getFirstOrNull(List<T> items) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        return items.getFirst();
    }

    private static String normalizeCmsCookie(String cookie) {
        String trimmed = cookie.trim();
        return trimmed.contains("=") ? trimmed : "cms=" + trimmed;
    }

    private static Premio emptyPremio() {
        Premio premio = new Premio();
        premio.setCantidad(BigDecimal.ZERO);
        premio.setEstado(EstadoSorteo.NO_INICIADO);
        return premio;
    }

    /**
     * Obtiene el premio para un decimo. Si hay error o datos no disponibles, devuelve un Premio con cantidad 0.
     */
    public Premio getPremio(Sorteo sorteo, String numero) throws IOException {
        try {
            warmUpLoterias();
            PremioDecimoCache cache = getPremioCache(sorteo);
            if (cache == null) {
                return emptyPremio();
            }
            String normalized = normalizeDecimo(numero);
            if (normalized == null) {
                return emptyPremio();
            }
            long premio = cache.premiosPorDecimo.getOrDefault(normalized, 0L);
            return PremioConverter.get(cache.estado, cache.fechaSorteo, premio, cache.importePorDefecto);
        } catch (FeignException e) {
            LOG.error("Error al obtener el premio", e);
            return emptyPremio();
        } catch (RuntimeException e) {
            throw new IOException("Error al obtener el premio", e);
        }
    }

    private PremioDecimoCache getPremioCache(Sorteo sorteo) throws IOException {
        String fecha = getFechaSorteo(sorteo, LocalDate.now(MADRID)).format(DATE_FORMAT);
        synchronized (premioCache) {
            PremioDecimoCache cached = premioCache.get(sorteo);
            if (cached != null && fecha.equals(cached.fechaConsulta)) {
                return cached;
            }
        }
        List<SorteoConEscrutinioResponse> sorteos = resultadosApi.getSorteosConEscrutinio(fecha, fecha);
        SorteoConEscrutinioResponse sorteoResponse = getFirstOrNull(sorteos);
        if (sorteoResponse == null) {
            return null;
        }
        if (sorteoResponse.getIdSorteo() == null || sorteoResponse.getIdSorteo().isBlank()) {
            return null;
        }
        PremioDecimoResponse premioResponse = parsePremioDecimo(resultadosApi.getPremioDecimo(
                sorteoResponse.getIdSorteo()));
        if (premioResponse == null || premioResponse.getImportePorDefecto() <= 0) {
            return null;
        }
        PremioDecimoCache cache = buildPremioCache(fecha, sorteoResponse, premioResponse);
        synchronized (premioCache) {
            premioCache.put(sorteo, cache);
        }
        return cache;
    }

    /**
     * Obtiene el resumen del sorteo del Nino. Devuelve null si no hay datos o hay error de red.
     */
    public ResumenNino getResumenNino() throws IOException {
        try {
            warmUpLoterias();
            String fecha = getFechaSorteo(Sorteo.NINO, LocalDate.now(MADRID)).format(DATE_FORMAT);
            List<SorteoNavidadResponse> sorteos = resultadosApi.getResumenNavidad(fecha, fecha);
            SorteoNavidadResponse sorteo = getFirstOrNull(sorteos);
            if (sorteo == null) {
                return null;
            }
            return ResumenNinoConverter.get(BASE_URL_SORTEOS, sorteo);
        } catch (FeignException e) {
            LOG.error("Error al obtener el resumen del Nino", e);
            return null;
        } catch (RuntimeException e) {
            throw new IOException("Error al obtener el resumen del Nino", e);
        }
    }

    private void warmUpLoterias() {
        if (loteriasWarmup.get()) {
            return;
        }
        synchronized (loteriasWarmup) {
            if (loteriasWarmup.get()) {
                return;
            }
            if (!attemptWarmup()) {
                return;
            }
            loteriasWarmup.set(true);
        }
    }

    private boolean attemptWarmup() {
        Request request = new Request.Builder()
                .url(BASE_URL_SORTEOS + "/")
                .header("User-Agent", LOTERIAS_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "es-ES,es;q=0.9")
                .header("Referer", "https://www.loteriasyapuestas.es/")
                .header("Cache-Control", "no-cache")
                .build();
        try (okhttp3.Response response = rawClient.newCall(request).execute()) {
            return response.isSuccessful();
        } catch (IOException ignored) {
            return false;
        }
    }

    private PremioDecimoResponse parsePremioDecimo(Response response) throws IOException {
        if (response == null || response.body() == null) {
            return null;
        }
        String raw;
        try (var stream = response.body().asInputStream()) {
            raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if ("E019".equals(trimmed) || "\"E019\"".equals(trimmed)) {
            throw new PremioDecimoNoDisponibleException("Premio no disponible para el sorteo solicitado");
        }
        return OBJECT_MAPPER.readValue(trimmed, PremioDecimoResponse.class);
    }

    private PremioDecimoCache buildPremioCache(String fechaConsulta, SorteoConEscrutinioResponse sorteoResponse,
                                               PremioDecimoResponse premioResponse) {
        PremioDecimoCache cache = new PremioDecimoCache();
        cache.fechaConsulta = fechaConsulta;
        cache.estado = sorteoResponse.getEstado();
        cache.fechaSorteo = sorteoResponse.getFechaSorteo();
        cache.importePorDefecto = premioResponse.getImportePorDefecto();
        cache.premiosPorDecimo = new HashMap<>();
        if (premioResponse.getCompruebe() == null) {
            return cache;
        }
        for (PremioDecimoResponse.PremioDetalle premio : premioResponse.getCompruebe()) {
            if (premio == null) {
                continue;
            }
            String decimo = normalizeDecimo(premio.getDecimo());
            if (decimo != null) {
                cache.premiosPorDecimo.put(decimo, premio.getPrize());
            }
        }
        return cache;
    }

    private String normalizeDecimo(String numero) {
        return SorteoResponseConverterUtils.normalizeDecimo(numero, true);
    }

    /**
     * Obtiene el resumen del sorteo de Navidad. Devuelve null si no hay datos o hay error de red.
     */
    public ResumenNavidad getResumenNavidad() throws IOException {
        return getResumenNavidad(LocalDate.now(MADRID));
    }

    ResumenNavidad getResumenNavidad(LocalDate hoy) throws IOException {
        try {
            warmUpLoterias();
            LocalDate fechaSorteo = getFechaSorteo(Sorteo.NAVIDAD, hoy);
            String fecha = fechaSorteo.format(DATE_FORMAT);
            List<SorteoNavidadResponse> sorteos = resultadosApi.getResumenNavidad(fecha, fecha);
            if (sorteos != null && sorteos.isEmpty() && fechaSorteo.equals(hoy)) {
                return getResumenEnDirecto(hoy);
            }
            SorteoNavidadResponse sorteo = getFirstOrNull(sorteos);
            return sorteo == null ? null : ResumenNavidadConverter.get(BASE_URL_SORTEOS, sorteo);
        } catch (FeignException e) {
            LOG.error("Error al obtener el resumen de Navidad", e);
            return null;
        } catch (RuntimeException e) {
            throw new IOException("Error al obtener el resumen de Navidad", e);
        }
    }

    private ResumenNavidad getResumenEnDirecto(LocalDate hoy) throws IOException {
        try (Response response = resultadosApi.getResultadosEnDirecto()) {
            if (response.status() != 200 || response.body() == null) {
                throw new IOException("Resultados en directo de SELAE: HTTP " + response.status());
            }
            JsonNode datos = OBJECT_MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body().asInputStream());
            if (datos == null || !"N".equals(datos.path("tipoSorteo").asText())
                    || !datos.path("fechaSorteo").asText().startsWith(hoy + "T")) {
                return null;
            }
            SorteoNavidadResponse sorteo = OBJECT_MAPPER.treeToValue(datos, SorteoNavidadResponse.class);
            ResumenNavidad resumen = ResumenNavidadConverter.get(BASE_URL_SORTEOS, sorteo);
            resumen.setEstado(EstadoSorteo.EN_PROCESO);
            resumen.setFechaActualizacion(LocalDateTime.now());
            resumen.setUrlPDF(null);
            return resumen;
        }
    }

    private interface LoteriaResultadosApi {
        @RequestLine("GET /servicios/resultados1")
        Response getResultadosEnDirecto();

        @RequestLine("GET " + BUSCADOR + "?fechaInicioInclusiva={fechaInicioInclusiva}"
                + "&fechaFinInclusiva={fechaFinInclusiva}&game_id=LNAC&celebrados=true")
        List<SorteoNavidadResponse> getResumenNavidad(
                @Param("fechaInicioInclusiva") String fechaInicioInclusiva,
                @Param("fechaFinInclusiva") String fechaFinInclusiva
        );

        @RequestLine("GET /servicios/buscadorSorteosConEscrutinio?fechaInicioInclusiva={fechaInicioInclusiva}"
                + "&fechaFinInclusiva={fechaFinInclusiva}&game_id=LNAC&limiteMaxResultados=1")
        List<SorteoConEscrutinioResponse> getSorteosConEscrutinio(
                @Param("fechaInicioInclusiva") String fechaInicioInclusiva,
                @Param("fechaFinInclusiva") String fechaFinInclusiva
        );

        @RequestLine("GET /servicios/premioDecimoWeb?idsorteo={idsorteo}")
        Response getPremioDecimo(@Param("idsorteo") String idsorteo);
    }

    private static class PremioDecimoCache {
        private String fechaConsulta;
        private String estado;
        private String fechaSorteo;
        private int importePorDefecto;
        private Map<String, Long> premiosPorDecimo;
    }

    private static class PrefixedJsonDecoder implements Decoder {
        private static final String SIN_REGISTROS =
                "No se ha encontrado ningún registro para los parámetros introducidos.";

        @Override
        public Object decode(Response response, Type type) throws IOException {
            if (response.body() == null) {
                return null;
            }
            String raw;
            try (var stream = response.body().asInputStream()) {
                byte[] bytes = stream.readAllBytes();
                raw = new String(bytes, StandardCharsets.UTF_8);
            }
            int prefixIndex = raw.indexOf('=');
            String json = prefixIndex >= 0 ? raw.substring(prefixIndex + 1) : raw;
            // El buscador también representa una lista vacía con una cadena JSON.
            if (response.status() == 200 && response.request().url().startsWith(BASE_URL_SORTEOS + BUSCADOR + "?")
                    && json.stripLeading().startsWith("\"")) {
                String mensaje = OBJECT_MAPPER.readerFor(String.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
                if (SIN_REGISTROS.equals(mensaje)) {
                    return List.of();
                }
            }
            return OBJECT_MAPPER.readValue(json, OBJECT_MAPPER.constructType(type));
        }
    }

    private static class InMemoryCookieJar implements CookieJar {
        private final Map<String, List<Cookie>> store = new ConcurrentHashMap<>();

        @Override
        public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
            store.put(url.host(), new ArrayList<>(cookies));
        }

        @Override
        public List<Cookie> loadForRequest(HttpUrl url) {
            List<Cookie> cookies = store.get(url.host());
            return cookies == null ? List.of() : cookies;
        }

        private String getCookieHeader() {
            List<Cookie> cookies = store.get("www.loteriasyapuestas.es");
            if (cookies == null || cookies.isEmpty()) {
                return null;
            }
            StringBuilder header = new StringBuilder();
            for (Cookie cookie : cookies) {
                if (!header.isEmpty()) {
                    header.append("; ");
                }
                header.append(cookie.name()).append('=').append(cookie.value());
            }
            return header.toString();
        }
    }
}

package io.github.jcprieto.lib.loteria.conexion;

import io.github.jcprieto.lib.loteria.enumeradores.EstadoSorteo;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import static org.junit.Assert.*;

public class ConexionSelaeTest {

    private static final LocalDate NAVIDAD = LocalDate.of(2026, 12, 22);
    private static final String BUSCADOR = "/servicios/buscadorSorteos";
    private static final String SIN_DATOS =
            "\"No se ha encontrado ning\\u00fan registro para los par\\u00e1metros introducidos.\"";

    private Response respuesta(String ruta, int codigo, String contenido) {
        return new Response.Builder()
                .request(new Request.Builder().url("https://www.loteriasyapuestas.es" + ruta).build())
                .protocol(Protocol.HTTP_1_1)
                .code(codigo)
                .message("test")
                .body(ResponseBody.create(contenido, MediaType.get("application/json")))
                .build();
    }

    private Conexion conexion(String buscador, String directo) {
        return conexion(200, buscador, 200, directo);
    }

    private Conexion conexion(int estadoBuscador, String buscador, int estadoDirecto, String directo) {
        OkHttpClient cliente = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    String ruta = chain.request().url().encodedPath();
                    return switch (ruta) {
                        case BUSCADOR -> respuesta(ruta, estadoBuscador, buscador);
                        case "/servicios/resultados1" -> {
                            assertNotNull("Consulta inesperada al servicio en directo", directo);
                            assertEquals("es-ES,es;q=0.9", chain.request().header("Accept-Language"));
                            yield respuesta(ruta, estadoDirecto, directo);
                        }
                        case "/" -> respuesta(ruta, 200, "");
                        default -> throw new AssertionError(ruta);
                    };
                }).build();
        return new Conexion(cliente);
    }

    @Test
    public void noConsultaDirectoSinListaVaciaValida() throws IOException {
        for (String contenido : List.of("\"Otro error\"", "\"cadena incompleta", SIN_DATOS + " 1", "null")) {
            assertNull(conexion(contenido, null).getResumenNavidad(NAVIDAD));
        }
        assertNull(conexion(500, SIN_DATOS, 200, null).getResumenNavidad(NAVIDAD));
    }

    @Test
    public void sinDatosFueraDeNavidad() throws IOException {
        assertNull(conexion(SIN_DATOS, null).getResumenNino());
        assertNull(conexion("[]", null).getResumenNavidad(NAVIDAD.plusDays(1)));
        assertNull(conexion(SIN_DATOS, null).getResumenNavidad(NAVIDAD.minusDays(1)));
    }

    @Test
    public void propagaErrorDelServicioEnDirecto() {
        assertThrows(IOException.class, () -> conexion(200, "[]", 503, "").getResumenNavidad(NAVIDAD));
    }

    @Test
    public void usaPremiosEnDirectoCuandoElBuscadorAunNoTieneResultados() throws IOException {
        String directo = """
                {"tipoSorteo":"N","fechaSorteo":"2026-12-22T08:30:00.000Z",
                 "primerPremio":{"decimo":"00123"},"segundoPremio":null,
                 "tercerosPremios":[{"decimo":null}],"cuartosPremios":[{"decimo":"45001"}],
                 "quintosPremios":[{"decimo":"01234"},{"decimo":null}]}
                """;
        var resumen = conexion(SIN_DATOS, directo).getResumenNavidad(NAVIDAD);
        assertEquals("00123", resumen.getGordo());
        assertNull(resumen.getSegundo());
        assertNull(resumen.getTercero());
        assertEquals(List.of("45001"), resumen.getCuarto());
        assertEquals(List.of("01234"), resumen.getQuinto());
        assertEquals(EstadoSorteo.EN_PROCESO, resumen.getEstado());
        assertNotNull(resumen.getFechaActualizacion());
        assertNull(resumen.getUrlPDF());
    }

    @Test
    public void descartaDatosDeOtroSorteo() throws IOException {
        String directo = """
                {"tipoSorteo":"N","fechaSorteo":"2025-12-22T08:30:00.000Z","primerPremio":{"decimo":"00123"}}
                """;
        assertNull(conexion("[]", directo).getResumenNavidad(NAVIDAD));
        String otroTipo = directo.replace("2025", "2026").replace("\"N\"", "\"X\"");
        assertNull(conexion("[]", otroTipo).getResumenNavidad(NAVIDAD));
    }

    @Test
    public void priorizaElResultadoPublicadoEnElBuscador() throws IOException {
        String publicado = """
                [{"estado":"cerrado","primerPremio":{"decimo":"23456"}}]
                """;
        var resumen = conexion(publicado, null).getResumenNavidad(NAVIDAD);
        assertEquals("23456", resumen.getGordo());
        assertEquals(EstadoSorteo.TERMINADO, resumen.getEstado());
    }
}

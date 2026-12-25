package com.sujistudy.desktop;

import com.sujistudy.auth.DesktopIpcFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopIpcFilterTest {

    private static final String TOKEN = "test-ipc-secret";

    @Test
    void blankExpectedTokenPassesApiRequestsThrough() throws Exception {
        for (String token : new String[]{null, "", "   "}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/desktop/status");
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] passed = {false};

            new DesktopIpcFilter(token).doFilter(request, response, (req, res) -> passed[0] = true);

            assertTrue(passed[0]);
            assertEquals(200, response.getStatus());
        }
    }

    @Test
    void configuredTokenRejectsMissingEmptyAndWrongHeadersWith401Json() throws Exception {
        DesktopIpcFilter filter = new DesktopIpcFilter(TOKEN);

        for (String header : new String[]{null, "", "wrong-token", TOKEN + "x"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/desktop/status");
            if (header != null) {
                request.addHeader("X-Desktop-Token", header);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] passed = {false};

            filter.doFilter(request, response, (req, res) -> passed[0] = true);

            assertFalse(passed[0]);
            assertEquals(401, response.getStatus());
            String body = response.getContentAsString();
            assertTrue(body.contains("DESKTOP_IPC_UNAUTHORIZED"));
            assertTrue(body.contains("桌面端本地访问凭证无效"));
        }
    }

    @Test
    void configuredTokenGatesExactApiPathAndAllApiPrefixes() throws Exception {
        DesktopIpcFilter filter = new DesktopIpcFilter(TOKEN);

        for (String path : new String[]{"/api", "/api/", "/api/desktop/status", "/api/unknown-endpoint"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] passed = {false};

            filter.doFilter(request, response, (req, res) -> passed[0] = true);

            assertFalse(passed[0]);
            assertEquals(401, response.getStatus());
        }
    }

    @Test
    void configuredTokenAllowsNonApiPathsWithoutHeaderAndApiPathsWithMatchingHeader() throws Exception {
        DesktopIpcFilter filter = new DesktopIpcFilter(TOKEN);

        for (String path : new String[]{"/", "/index.html", "/workspace/notes", "/assets/app.js"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] passed = {false};

            filter.doFilter(request, response, (req, res) -> passed[0] = true);

            assertTrue(passed[0]);
            assertEquals(200, response.getStatus());
        }

        MockHttpServletRequest apiRequest = new MockHttpServletRequest("GET", "/api/desktop/status");
        apiRequest.addHeader("X-Desktop-Token", TOKEN);
        MockHttpServletResponse apiResponse = new MockHttpServletResponse();
        boolean[] apiPassed = {false};

        filter.doFilter(apiRequest, apiResponse, (req, res) -> apiPassed[0] = true);

        assertTrue(apiPassed[0]);
        assertEquals(200, apiResponse.getStatus());
    }
}

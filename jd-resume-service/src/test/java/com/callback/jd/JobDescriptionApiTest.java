package com.callback.jd;

import org.junit.jupiter.api.Tag;
import com.callback.security.jwt.JwtValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The job-description API through the real security filter chain (H2 in place of Postgres). Token
 * verification is mocked, since common-security's tests cover it: "token-for:&lt;email&gt;" is a valid
 * token for that email. What's under test is this service's own rules: no token means 401, and a
 * JD belongs to its creator — anyone else gets the same 404 as for an id that doesn't exist.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class JobDescriptionApiTest {

    private static final String JD_JSON = """
            {"rawText":"Backend engineer: Java 21, Spring Boot, Kafka.","role":"Backend Engineer","company":"Acme"}""";

    @MockitoBean
    private JwtValidator jwtValidator;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    private String owner;

    @BeforeEach
    void setUp() {
        when(jwtValidator.isValid(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).startsWith("token-for:"));
        when(jwtValidator.extractEmail(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).substring("token-for:".length()));
        owner = "owner-" + UUID.randomUUID() + "@example.com";
    }

    @Test
    void everyJdEndpointNeedsAToken() throws Exception {
        mvc.perform(post("/jd").contentType(MediaType.APPLICATION_JSON).content(JD_JSON)).andExpect(status().isUnauthorized());
        mvc.perform(get("/jd")).andExpect(status().isUnauthorized());
        mvc.perform(get("/jd/{id}", UUID.randomUUID())).andExpect(status().isUnauthorized());
        mvc.perform(post("/jd").header("Authorization", "Bearer forged")
                .contentType(MediaType.APPLICATION_JSON).content(JD_JSON)).andExpect(status().isUnauthorized());
    }

    @Test
    void healthNeedsNoToken() throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk());
    }

    @Test
    void createReturns201WithTheStoredFieldsButNotTheRawText() throws Exception {
        mvc.perform(as(owner, post("/jd").contentType(MediaType.APPLICATION_JSON).content(JD_JSON)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.role").value("Backend Engineer"))
                .andExpect(jsonPath("$.company").value("Acme"))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.rawText").doesNotExist());
    }

    @Test
    void theOwnerCanReadTheJdAndItsText() throws Exception {
        String id = create(owner, JD_JSON);

        mvc.perform(as(owner, get("/jd/{id}", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
        mvc.perform(as(owner, get("/jd/{id}/text", id)))
                .andExpect(status().isOk())
                .andExpect(content().string("Backend engineer: Java 21, Spring Boot, Kafka."));
    }

    @Test
    void anotherUserGetsTheSame404AsForAMissingId() throws Exception {
        String id = create(owner, JD_JSON);
        String other = "other-" + UUID.randomUUID() + "@example.com";

        mvc.perform(as(other, get("/jd/{id}", id))).andExpect(status().isNotFound());
        mvc.perform(as(other, get("/jd/{id}/text", id))).andExpect(status().isNotFound());
        mvc.perform(as(owner, get("/jd/{id}", UUID.randomUUID()))).andExpect(status().isNotFound());
    }

    @Test
    void theListHoldsOnlyTheCallersOwnJds() throws Exception {
        String mine = create(owner, JD_JSON);
        create("other-" + UUID.randomUUID() + "@example.com", JD_JSON);

        String body = mvc.perform(as(owner, get("/jd"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode list = json.readTree(body);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("id").asText()).isEqualTo(mine);
    }

    @Test
    void roleAndRawTextAreRequiredButCompanyIsOptional() throws Exception {
        mvc.perform(as(owner, post("/jd").contentType(MediaType.APPLICATION_JSON)
                .content("{\"rawText\":\"  \",\"role\":\"Engineer\"}"))).andExpect(status().isBadRequest());
        mvc.perform(as(owner, post("/jd").contentType(MediaType.APPLICATION_JSON)
                .content("{\"rawText\":\"Some JD\"}"))).andExpect(status().isBadRequest());
        mvc.perform(as(owner, post("/jd").contentType(MediaType.APPLICATION_JSON)
                .content("{\"rawText\":\"Some JD\",\"role\":\"Engineer\"}")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.company").doesNotExist());
    }

    @Test
    void aMalformedIdIs400NotA500() throws Exception {
        mvc.perform(as(owner, get("/jd/{id}", "not-a-uuid"))).andExpect(status().isBadRequest());
    }

    private String create(String email, String body) throws Exception {
        String response = mvc.perform(as(email, post("/jd").contentType(MediaType.APPLICATION_JSON).content(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asText();
    }

    private static MockHttpServletRequestBuilder as(String email, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer token-for:" + email);
    }
}

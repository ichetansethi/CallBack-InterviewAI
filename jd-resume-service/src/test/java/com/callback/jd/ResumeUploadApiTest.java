package com.callback.jd;

import org.junit.jupiter.api.Tag;
import com.callback.jd.service.FileStorageService;
import com.callback.security.jwt.JwtValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.InputStream;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Resume upload rules through the real security filter chain (H2; token verification mocked as in
 * JobDescriptionApiTest). ResumeTextExtractionTest covers what text comes out of a good file; this
 * covers what gets in at all: auth, PDF/DOCX only, non-empty, at most 5MB, and that a file whose text
 * can't be extracted is still accepted. File storage is stubbed so the tests leave nothing on disk;
 * LocalFileStorageServiceTest covers it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class ResumeUploadApiTest {

    private static final String PDF = "application/pdf";
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    @MockitoBean
    private JwtValidator jwtValidator;

    @MockitoBean
    private FileStorageService storage;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    private String owner;

    @BeforeEach
    void setUp() {
        when(jwtValidator.isValid(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).startsWith("token-for:"));
        when(jwtValidator.extractEmail(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).substring("token-for:".length()));
        when(storage.store(org.mockito.ArgumentMatchers.any(), anyString())).thenAnswer(inv -> UUID.randomUUID().toString());
        owner = "owner-" + UUID.randomUUID() + "@example.com";
    }

    @Test
    void uploadingNeedsAToken() throws Exception {
        mvc.perform(multipart("/resumes").file(file("cv.pdf", PDF, samplePdf())))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/resumes")).andExpect(status().isUnauthorized());
    }

    @Test
    void aPdfUploadReturns201WithMetadataButNoStorageKey() throws Exception {
        byte[] pdf = samplePdf();

        mvc.perform(as(owner, multipart("/resumes").file(file("cv.pdf", PDF, pdf))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.originalFilename").value("cv.pdf"))
                .andExpect(jsonPath("$.contentType").value(PDF))
                .andExpect(jsonPath("$.fileSizeBytes").value(pdf.length))
                .andExpect(jsonPath("$.storageKey").doesNotExist());
    }

    @Test
    void onlyPdfAndDocxAreAccepted() throws Exception {
        for (String type : new String[] {"text/plain", "application/msword", "image/png", "application/octet-stream"}) {
            mvc.perform(as(owner, multipart("/resumes").file(file("cv.bin", type, "hello".getBytes()))))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void anEmptyFileIsRejected() throws Exception {
        mvc.perform(as(owner, multipart("/resumes").file(file("cv.pdf", PDF, new byte[0]))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aFileOver5MbIsRejectedAndOneAtTheLimitIsAccepted() throws Exception {
        // The service's own 5MB limit; the multipart limit (10MB) is higher, so the service decides.
        // Not real PDFs, so extraction yields nothing, which is allowed (see the corrupt-file test).
        mvc.perform(as(owner, multipart("/resumes").file(file("big.pdf", PDF, new byte[5 * 1024 * 1024 + 1]))))
                .andExpect(status().isBadRequest());
        mvc.perform(as(owner, multipart("/resumes").file(file("max.pdf", PDF, new byte[5 * 1024 * 1024]))))
                .andExpect(status().isCreated());
    }

    @Test
    void aFileWhoseTextCannotBeExtractedIsStillAccepted() throws Exception {
        String id = upload(owner, file("corrupt.docx", DOCX, "not really a docx".getBytes()));

        mvc.perform(as(owner, get("/resumes/{id}/text", id)))
                .andExpect(status().isOk())
                .andExpect(content().string(""));
    }

    @Test
    void anotherUserGetsTheSame404AsForAMissingId() throws Exception {
        String id = upload(owner, file("cv.pdf", PDF, samplePdf()));
        String other = "other-" + UUID.randomUUID() + "@example.com";

        mvc.perform(as(other, get("/resumes/{id}", id))).andExpect(status().isNotFound());
        mvc.perform(as(owner, get("/resumes/{id}", UUID.randomUUID()))).andExpect(status().isNotFound());
        mvc.perform(as(owner, get("/resumes/{id}", id))).andExpect(status().isOk());
    }

    @Test
    void theListHoldsOnlyTheCallersOwnResumes() throws Exception {
        String mine = upload(owner, file("cv.pdf", PDF, samplePdf()));
        upload("other-" + UUID.randomUUID() + "@example.com", file("cv.pdf", PDF, samplePdf()));

        JsonNode list = json.readTree(mvc.perform(as(owner, get("/resumes")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("id").asText()).isEqualTo(mine);
    }

    private String upload(String email, MockMultipartFile file) throws Exception {
        String body = mvc.perform(as(email, multipart("/resumes").file(file)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asText();
    }

    private static MockMultipartFile file(String name, String contentType, byte[] bytes) {
        return new MockMultipartFile("file", name, contentType, bytes);
    }

    private static byte[] samplePdf() throws Exception {
        try (InputStream in = new ClassPathResource("fixtures/sample-resume.pdf").getInputStream()) {
            return in.readAllBytes();
        }
    }

    private static MockHttpServletRequestBuilder as(String email, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer token-for:" + email);
    }
}

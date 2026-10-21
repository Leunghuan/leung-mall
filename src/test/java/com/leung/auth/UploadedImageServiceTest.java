package com.leung.auth;

import cn.dev33.satoken.exception.NotPermissionException;
import com.leung.config.BusinessException;
import com.leung.service.UploadedImageService;
import com.leung.controller.UploadController;
import com.leung.config.WebExceptionAdvice;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class UploadedImageServiceTest {
    @TempDir Path root;
    private StageOneDatabase database;
    private SaTestContext sa;
    private UploadedImageService images;

    @BeforeEach void setUp() throws Exception {
        database = new StageOneDatabase();
        RbacRepository repository = database.repository();
        sa = new SaTestContext(repository);
        images = new UploadedImageService(database.imageMapper, new AccessService(repository), root.toString(), 2_097_152);
        sa.login(1);
    }

    @AfterEach void tearDown() throws Exception {
        if (sa != null) sa.close();
        if (database != null) database.close();
    }

    private MockMultipartFile png(int width) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, 1, BufferedImage.TYPE_INT_RGB), "png", bytes);
        return new MockMultipartFile("file", "untrusted.html", "text/html", bytes.toByteArray());
    }

    @Test void detectsContentAndRecordsOwner() throws Exception {
        String name = images.upload(png(1));
        assertTrue(name.endsWith(".png"));
        assertTrue(Files.isRegularFile(root.resolve(name.substring(1))));
        assertEquals(Long.valueOf(1), database.jdbc.queryForObject(
                "SELECT user_id FROM tb_uploaded_image WHERE file_name = ?", Long.class, name));
        assertEquals(root.resolve(name.substring(1)), images.readableImage(name));
    }

    @Test void ownerCanDeleteImage() throws Exception {
        String name = images.upload(png(1));
        images.delete(name);
        assertFalse(Files.exists(root.resolve(name.substring(1))));
        assertEquals(Integer.valueOf(0), database.jdbc.queryForObject("SELECT COUNT(*) FROM tb_uploaded_image", Integer.class));
    }

    @Test void anotherUserCannotDeleteImage() throws Exception {
        String name = images.upload(png(1));
        sa.login(2);
        assertThrows(NotPermissionException.class, () -> images.delete(name));
        assertTrue(Files.exists(root.resolve(name.substring(1))));
    }

    @Test void administratorCanDeleteUploadedImage() throws Exception {
        String name = images.upload(png(1));
        sa.login(3);
        images.delete(name);
        assertFalse(Files.exists(root.resolve(name.substring(1))));
    }

    @Test void invalidPathsCannotReachFilesystem() throws Exception {
        Path outside = root.resolve("outside.txt");
        Files.write(outside, new byte[]{42});
        for (String name : new String[]{"../outside.txt", "/blogs/../outside.txt", "C:\\Windows\\win.ini", "\\\\server\\file"}) {
            assertThrows(BusinessException.class, () -> images.delete(name));
        }
        assertEquals(42, Files.readAllBytes(outside)[0]);
    }

    @Test void unrecordedHistoricalImageCannotBeDeleted() {
        assertThrows(BusinessException.class,
                () -> images.delete("/blogs/a/b/00000000-0000-0000-0000-000000000000.png"));
    }

    @Test void unrecordedImageCannotBeServed() {
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> images.readableImage("/blogs/a/b/00000000-0000-0000-0000-000000000000.png"));
    }

    @Test void validPublicImageResponseHasImageTypeAndNosniff() throws Exception {
        String name = images.upload(png(1));
        MockMvcBuilders.standaloneSetup(new UploadController(images))
                .setControllerAdvice(new WebExceptionAdvice())
                .addInterceptors(new AuthorizationInterceptor(false)).addFilter(sa.filter()).build()
                .perform(get("/upload/images/" + name.substring("/blogs/".length())))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
    }

    @Test void truncatedImageIsRejectedAsValidationFailure() {
        byte[] signature = new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10};
        assertThrows(BusinessException.class,
                () -> images.upload(new MockMultipartFile("file", "image.png", "image/png", signature)));
    }

    @Test void htmlDisguisedAsPngIsRejected() {
        assertThrows(BusinessException.class, () -> images.upload(
                new MockMultipartFile("file", "image.png", "image/png", "<script>alert(1)</script>".getBytes())));
    }

    @Test void sizeAndDimensionLimitsAreEnforced() throws Exception {
        assertThrows(BusinessException.class, () -> images.upload(
                new MockMultipartFile("file", "image.png", "image/png", new byte[2_097_153])));
        MockMultipartFile wide = png(4097);
        assertThrows(BusinessException.class, () -> images.upload(wide));
    }

    @Test void sqlFailureDoesNotLeaveUploadedFile() throws Exception {
        database.jdbc.execute("DROP TABLE tb_uploaded_image");
        MockMultipartFile file = png(1);
        assertThrows(RuntimeException.class, () -> images.upload(file));
        try (Stream<Path> paths = Files.walk(root)) {
            assertEquals(0, paths.filter(Files::isRegularFile).count());
        }
    }

    @Test void retryCanFinishDatabaseCleanupWhenFileAlreadyMissing() throws Exception {
        String name = images.upload(png(1));
        Files.delete(root.resolve(name.substring(1)));
        images.delete(name);
        assertEquals(Integer.valueOf(0), database.jdbc.queryForObject("SELECT COUNT(*) FROM tb_uploaded_image", Integer.class));
    }
}

package vn.bigcity.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Thư mục chứa các tệp {@code <id>.properties}. Ghi qua tệp tạm rồi đổi tên nguyên tử để không hỏng
 * dữ liệu khi máy tắt đột ngột. Dùng luồng byte (ISO-8859-1 + \\u) giống dữ liệu cũ.
 */
public final class PropertiesStore {
    private final Path directory;

    public PropertiesStore(Path directory) throws IOException {
        this.directory = Files.createDirectories(directory);
    }

    public Properties read(String id) throws IOException {
        Path path = directory.resolve(id + ".properties");
        if (!Files.isRegularFile(path)) return null;
        return load(path);
    }

    public List<Properties> readAll() throws IOException {
        List<Properties> records = new ArrayList<>();
        try (var files = Files.newDirectoryStream(directory, "*.properties")) {
            for (Path file : files) records.add(load(file));
        }
        return records;
    }

    public void delete(String id) throws IOException {
        Files.deleteIfExists(directory.resolve(id + ".properties"));
    }

    public void save(String id, Properties record) throws IOException {
        Path pending = Files.createTempFile(directory, "record-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(pending)) {
                record.store(output, null);
            }
            Files.move(pending, directory.resolve(id + ".properties"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static Properties load(Path path) throws IOException {
        Properties record = new Properties();
        try (InputStream input = Files.newInputStream(path)) {
            record.load(input);
        }
        return record;
    }
}

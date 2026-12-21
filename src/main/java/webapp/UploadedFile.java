package webapp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A file sent with a multipart/form-data form ({@code <input type="file">}). */
public final class UploadedFile {
    private final String field, fileName, contentType;
    private final byte[] data;

    UploadedFile(String field, String fileName, String contentType, byte[] data) {
        this.field = field; this.contentType = contentType; this.data = data;
        // Browsers send the base name; some old ones send a full path. Keep only the last segment.
        this.fileName = fileName.substring(Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\')) + 1);
    }

    /** The form field name. */
    public String field() { return field; }
    /**
     * The file name chosen by the user, without directories. It comes from the client: never trust it as a path
     * component without checking it (or generate your own name).
     */
    public String fileName() { return fileName; }
    public String contentType() { return contentType; }
    public int size() { return data.length; }
    public byte[] bytes() { return data.clone(); }
    /** Writes the content to the given file (overwriting it). */
    public void saveTo(Path target) throws IOException { Files.write(target, data); }
}

package tech.wenisch.contextcrate.service;

import java.io.ByteArrayInputStream;
import org.apache.tika.exception.WriteLimitReachedException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.ToXMLContentHandler;
import org.apache.tika.sax.WriteOutContentHandler;

/**
 * The text of PDF and Office files as XHTML, which keeps headings and tables. Files embedded in a
 * document are not opened, and there is no OCR.
 */
final class OfficeTextExtractor {
  static final int MAX_CHARACTERS = 5_000_000;
  private static final AutoDetectParser PARSER = new AutoDetectParser();

  record Extracted(String title, String xhtml) {}

  static final class UnreadableFileException extends Exception {
    UnreadableFileException(String message, Throwable cause) { super(message, cause); }
  }

  private OfficeTextExtractor() {}

  static Extracted extract(byte[] bytes, String filename) throws UnreadableFileException {
    var xhtml = new ToXMLContentHandler();
    var metadata = new Metadata();
    metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
    try (var input = TikaInputStream.get(new ByteArrayInputStream(bytes))) {
      // Without a parser in the context, embedded files are left alone.
      PARSER.parse(input, new WriteOutContentHandler(xhtml, MAX_CHARACTERS), metadata, new ParseContext());
    } catch (Exception e) {
      if (!WriteLimitReachedException.isWriteLimitReached(e))
        throw new UnreadableFileException("The file could not be read (damaged or password protected)", e);
    }
    String title = metadata.get(TikaCoreProperties.TITLE);
    return new Extracted(title == null || title.isBlank() ? null : title.strip(), xhtml.toString());
  }
}

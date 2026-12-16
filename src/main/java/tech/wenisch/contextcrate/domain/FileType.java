package tech.wenisch.contextcrate.domain;

import java.util.Locale;
import tech.wenisch.contextcrate.service.chunking.ImageFilter;
import tech.wenisch.contextcrate.service.chunking.LanguageRegistry;

/**
 * The kinds of files a job can switch off. A job stores what it leaves out, so that jobs saved before this choice
 * existed, and kinds added later, are read.
 */
public enum FileType {
  PDF("PDF", ".pdf", "file-text"),
  WORD("Word", ".docx .doc", "file-type"),
  EXCEL("Excel", ".xlsx .xls", "file-spreadsheet"),
  POWERPOINT("PowerPoint", ".pptx .ppt", "presentation"),
  MARKDOWN("Markdown", ".md .markdown", "hash"),
  TEXT("Plain text", ".txt .rst .adoc", "letter-text"),
  WEB("HTML", ".html .htm .xhtml", "globe"),
  CODE("Source code", ".java .py .js .ts .go and more, Dockerfile", "file-code"),
  DATA("Data and config", ".json .yaml .toml .xml .csv .ini", "braces"),
  IMAGES("Images", ".png .jpg .gif .webp .svg", "image"),
  /** Everything else that turns out to be text. */
  OTHER("Other text files", "Any other file that contains text", "file");

  private final String label;
  private final String extensions;
  private final String icon;

  FileType(String label, String extensions, String icon) {
    this.label = label;
    this.extensions = extensions;
    this.icon = icon;
  }

  public String label() { return label; }

  public String extensions() { return extensions; }

  /** Name of the lucide icon. */
  public String icon() { return icon; }

  /** Git repositories are read as text, so documents in a binary format are never taken from them. */
  public boolean readFromGit() {
    return this != PDF && this != WORD && this != EXCEL && this != POWERPOINT;
  }

  public static FileType of(String path) {
    String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    String extension = name.substring(name.lastIndexOf('.') + 1);
    if (name.indexOf('.') >= 0) {
      switch (extension) {
        case "pdf": return PDF;
        case "doc", "docx": return WORD;
        case "xls", "xlsx": return EXCEL;
        case "ppt", "pptx": return POWERPOINT;
        case "md", "markdown": return MARKDOWN;
        case "txt", "rst", "adoc": return TEXT;
        case "html", "htm", "xhtml": return WEB;
        case "json", "yml", "yaml", "toml", "xml", "ini", "properties", "csv": return DATA;
        default: break;
      }
    }
    if (ImageFilter.isImagePath(name)) return IMAGES;
    return LanguageRegistry.languageOf(name) != null ? CODE : OTHER;
  }
}

package tech.wenisch.contextcrate.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class FileTypeTest {
  @Test
  void sortsFilesByName() {
    assertThat(List.of("a/Report.PDF", "b.docx", "c.xls", "d.pptx", "README.md", "notes.txt", "index.html",
            "src/Main.java", "Dockerfile", "values.yaml", "logo.png", "LICENSE", "data.unknown").stream()
        .map(FileType::of))
        .containsExactly(FileType.PDF, FileType.WORD, FileType.EXCEL, FileType.POWERPOINT, FileType.MARKDOWN,
            FileType.TEXT, FileType.WEB, FileType.CODE, FileType.CODE, FileType.DATA, FileType.IMAGES,
            FileType.OTHER, FileType.OTHER);
  }

  @Test
  void aConfigurationKeepsWhatItLeavesOut() {
    var configuration = IngestionConfiguration.git(IngestionConfiguration.Git.defaults()).withExcludedTypes(List.of(FileType.CODE));

    assertThat(configuration.git().excludedTypes()).containsExactly(FileType.CODE);
    assertThat(configuration.withoutSecrets().git().excludedTypes()).containsExactly(FileType.CODE);
  }
}

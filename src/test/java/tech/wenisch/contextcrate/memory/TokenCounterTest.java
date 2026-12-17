package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TokenCounterTest {
  private final TokenCounter counter = new TokenCounter();

  @Test
  void countsWithTheChosenTokenizer() {
    assertThat(counter.count("o200k_base", "hello world")).isEqualTo(2);
    assertThat(counter.count("cl100k_base", "hello world")).isEqualTo(2);
    assertThat(counter.count("o200k_base", "")).isZero();
    assertThat(counter.cost("o200k_base", "hello world")).isEqualTo(2 + TokenCounter.MESSAGE_OVERHEAD);
  }

  @Test
  void rejectsAnUnknownTokenizer() {
    assertThatThrownBy(() -> counter.count("nope", "x")).isInstanceOf(IllegalArgumentException.class);
  }
}

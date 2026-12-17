package tech.wenisch.contextcrate.memory;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Counts tokens with one of the configurable OpenAI BPE tokenizers; exact for OpenAI models, close for others. */
@Component
public class TokenCounter {
  /** Tokens added per message for the role and the framing around it. */
  public static final int MESSAGE_OVERHEAD = 4;

  private final EncodingRegistry registry = Encodings.newLazyEncodingRegistry();
  private static final Map<String, EncodingType> TYPES =
      Map.of("o200k_base", EncodingType.O200K_BASE, "cl100k_base", EncodingType.CL100K_BASE);

  public int count(String tokenizer, String text) {
    var type = TYPES.get(tokenizer);
    if (type == null) throw new IllegalArgumentException("Unknown tokenizer: " + tokenizer);
    if (text == null || text.isEmpty()) return 0;
    Encoding encoding = registry.getEncoding(type);
    return encoding.countTokensOrdinary(text);
  }

  /** The cost of one history message: its tokens plus the framing overhead. */
  public int cost(String tokenizer, String text) {
    return count(tokenizer, text) + MESSAGE_OVERHEAD;
  }
}

package tech.wenisch.contextcrate.answer;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;

@Component
public class OpenAiCompatibleAnswerProvider implements AnswerGenerationProvider {
  private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(OpenAiCompatibleAnswerProvider.class);
  private final RuntimeProviderSettings settings;
  private final ObjectMapper mapper;
  private final HttpClient client;
  private tech.wenisch.contextcrate.metrics.CrateMetrics metrics = tech.wenisch.contextcrate.metrics.CrateMetrics.noop();
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setMetrics(tech.wenisch.contextcrate.metrics.CrateMetrics metrics) { this.metrics = metrics; }
  private void httpError(int status) { metrics.count("llm.http_errors", tech.wenisch.contextcrate.config.CrateContext.current(), "status", String.valueOf(status)); }

  public OpenAiCompatibleAnswerProvider(RuntimeProviderSettings settings, ObjectMapper mapper) {
    this.settings = settings; this.mapper = mapper;
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(60)).build();
  }
  @Override public boolean available() {
    var c=settings.effectiveAnswer(); return c.enabled() && c.baseUrl()!=null&&!c.baseUrl().isBlank()&&c.model()!=null&&!c.model().isBlank();
  }
  @Override public String model() { return settings.effectiveAnswer().model(); }
  @Override public String complete(List<Message> messages) throws Exception {
    return complete(messages, settings.effectiveAnswer().temperature());
  }
  @Override public String complete(List<Message> messages,double temperature) throws Exception {
    return complete(messages,temperature,settings.effectiveAnswer().maxOutputTokens());
  }
  @Override public String complete(List<Message> messages,double temperature,int maxOutputTokens) throws Exception {
    if (!available()) throw new IllegalStateException("Answer generation is not configured");
    var c=settings.effectiveAnswer();
    var response=client.send(request(c).POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
        Map.of("model",c.model(),"stream",false,"temperature",temperature,"max_tokens",maxOutputTokens,"messages",wire(messages))))).build(),HttpResponse.BodyHandlers.ofString());
    if(response.statusCode()/100!=2){httpError(response.statusCode());throw new IllegalStateException("Answer provider returned HTTP "+response.statusCode());}
    var content=mapper.readTree(response.body()).path("choices").path(0).path("message").path("content");
    if(content.isMissingNode()||content.isNull())throw new IllegalStateException("Answer provider returned no completion content");
    return content.asText();
  }
  @Override public void stream(List<Message> messages, Consumer<String> delta) throws Exception {
    if (!available()) throw new IllegalStateException("Answer generation is not configured");
    var c=settings.effectiveAnswer();
    var request=request(c);
    var body=Map.of("model",c.model(),"stream",true,"temperature",c.temperature(),"max_tokens",c.maxOutputTokens(),"messages",wire(messages));
    var response=client.send(request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofLines());
    if(response.statusCode()/100!=2){httpError(response.statusCode());throw new IllegalStateException("Answer provider returned HTTP "+response.statusCode());}
    try(var lines=response.body()) { lines.filter(line->line.startsWith("data:")).map(line->line.substring(5).trim()).takeWhile(data->!data.equals("[DONE]")).forEach(data->{try{var text=mapper.readTree(data).path("choices").path(0).path("delta").path("content");if(!text.isMissingNode()&&!text.isNull())delta.accept(text.asText());}catch(Exception e){throw new IllegalStateException("Invalid streaming response from answer provider",e);}}); }
  }
  @Override public ToolCompletion completeWithTools(List<Message> leading, List<Map<String,Object>> conversation, List<Object> tools, Object toolChoice, Boolean parallelToolCalls) throws Exception {
    if (!available()) throw new IllegalStateException("Answer generation is not configured");
    var c=settings.effectiveAnswer();
    List<Map<String,Object>> wire=new ArrayList<>(wire(leading));
    wire.addAll(conversation);
    Map<String,Object> body=new LinkedHashMap<>();
    body.put("model",c.model());body.put("stream",false);body.put("temperature",c.temperature());body.put("max_tokens",c.maxOutputTokens());body.put("messages",wire);
    if(tools!=null&&!tools.isEmpty())body.put("tools",tools);
    if(toolChoice!=null)body.put("tool_choice",toolChoice);
    if(parallelToolCalls!=null)body.put("parallel_tool_calls",parallelToolCalls);
    var response=client.send(request(c).POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    if(response.statusCode()/100!=2){
      httpError(response.statusCode());
      // The body usually says why (for example that the model has no function calling); it is for the operator's log, not for the client.
      log.warn("Answer provider rejected a tool request with HTTP {}: {}",response.statusCode(),abbreviate(response.body()));
      throw new ProviderHttpException(response.statusCode());
    }
    var choice=mapper.readTree(response.body()).path("choices").path(0);
    var message=choice.path("message");
    if(message.isMissingNode())throw new IllegalStateException("Answer provider returned no completion");
    var content=message.path("content");
    List<Object> calls=message.path("tool_calls").isArray()?mapper.convertValue(message.path("tool_calls"),new com.fasterxml.jackson.core.type.TypeReference<List<Object>>(){}):List.of();
    var finish=choice.path("finish_reason");
    return new ToolCompletion(content.isMissingNode()||content.isNull()?null:content.asText(),calls,finish.isMissingNode()||finish.isNull()?null:finish.asText());
  }
  private static String abbreviate(String text){return text==null?"":text.length()>500?text.substring(0,500)+"…":text;}
  /**
   * The messages as the OpenAI chat completions API expects them. A message without images is
   * {@code {role, content: "text"}}; with images the content is an array of {@code text} and
   * {@code image_url} parts, the pictures as {@code data:<mime>;base64,...} URLs.
   */
  static List<Map<String,Object>> wire(List<Message> messages) {
    List<Map<String,Object>> out=new ArrayList<>();
    for(Message m:messages){
      if(m.images().isEmpty()){out.add(Map.of("role",m.role(),"content",m.content()==null?"":m.content()));continue;}
      List<Map<String,Object>> parts=new ArrayList<>();
      parts.add(Map.of("type","text","text",m.content()==null?"":m.content()));
      for(Image image:m.images()){
        if(image.citation()>0)parts.add(Map.of("type","text","text","Image belonging to [SOURCE "+image.citation()+"]:"));
        parts.add(Map.of("type","image_url","image_url",Map.of("url","data:"+image.mime()+";base64,"+Base64.getEncoder().encodeToString(image.data()))));
      }
      out.add(Map.of("role",m.role(),"content",parts));
    }
    return out;
  }
  private static HttpRequest.Builder request(RuntimeProviderSettings.Answering c) {
    var request=HttpRequest.newBuilder(URI.create(c.baseUrl().replaceAll("/+$","")+"/chat/completions"))
        .timeout(Duration.ofSeconds(c.timeoutSeconds())).header("Content-Type","application/json");
    if(c.apiKey()!=null&&!c.apiKey().isBlank())request.header("Authorization","Bearer "+c.apiKey());
    if(c.headers()!=null)for(String h:c.headers().split("\\n")){int colon=h.indexOf(':');if(colon>0)request.header(h.substring(0,colon).trim(),h.substring(colon+1).trim());}
    return request;
  }
}

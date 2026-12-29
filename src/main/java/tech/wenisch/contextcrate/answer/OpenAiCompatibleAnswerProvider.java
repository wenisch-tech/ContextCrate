package tech.wenisch.contextcrate.answer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.util.OutboundUserAgent;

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
    try(var lines=response.body()) {
      lines.filter(line->line.startsWith("data:")).map(line->line.substring(5).trim()).takeWhile(data->!data.equals("[DONE]")).forEach(data->{
        String text;
        try{var node=mapper.readTree(data).path("choices").path(0).path("delta").path("content");text=node.isMissingNode()||node.isNull()?null:node.asText();}
        catch(Exception e){throw new IllegalStateException("Invalid streaming response from answer provider",e);}
        // Outside the try above: a consumer that stops the answer (the client left) must not be reported as a broken response.
        if(text!=null)delta.accept(text);
      });
      // Leaving this block closes the connection, which ends generation at the answer model when the consumer stopped early.
    }
  }
  @Override public ToolCompletion completeWithTools(List<Message> leading, List<Map<String,Object>> conversation, List<Object> tools, Object toolChoice, Boolean parallelToolCalls) throws Exception {
    if (!available()) throw new IllegalStateException("Answer generation is not configured");
    var c=settings.effectiveAnswer();
    var body=toolBody(c,leading,conversation,tools,toolChoice,parallelToolCalls,false);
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
  private static Map<String,Object> toolBody(RuntimeProviderSettings.Answering c,List<Message> leading,List<Map<String,Object>> conversation,List<Object> tools,Object toolChoice,Boolean parallelToolCalls,boolean stream) {
    List<Map<String,Object>> wire=new ArrayList<>(wire(leading));
    wire.addAll(conversation);
    Map<String,Object> body=new LinkedHashMap<>();
    body.put("model",c.model());body.put("stream",stream);body.put("temperature",c.temperature());body.put("max_tokens",c.maxOutputTokens());body.put("messages",wire);
    if(tools!=null&&!tools.isEmpty())body.put("tools",tools);
    if(toolChoice!=null)body.put("tool_choice",toolChoice);
    if(parallelToolCalls!=null)body.put("parallel_tool_calls",parallelToolCalls);
    return body;
  }
  @Override public ToolCompletion streamWithTools(List<Message> leading, List<Map<String,Object>> conversation, List<Object> tools, Object toolChoice, Boolean parallelToolCalls,
      Consumer<String> text, Consumer<List<Object>> toolCallDeltas) throws Exception {
    if (!available()) throw new IllegalStateException("Answer generation is not configured");
    var c=settings.effectiveAnswer();
    var body=toolBody(c,leading,conversation,tools,toolChoice,parallelToolCalls,true);
    var response=client.send(request(c).POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofLines());
    if(response.statusCode()/100!=2){
      httpError(response.statusCode());
      String why;try(var lines=response.body()){why=lines.limit(20).collect(java.util.stream.Collectors.joining("\n"));}
      log.warn("Answer provider rejected a tool request with HTTP {}: {}",response.statusCode(),abbreviate(why));
      throw new ProviderHttpException(response.statusCode());
    }
    var content=new StringBuilder();
    // The calls as the model builds them up, by index: its id and name arrive once, its arguments in pieces.
    var calls=new TreeMap<Integer,Map<String,Object>>();
    var finish=new String[1];
    try(var lines=response.body()) {
      lines.filter(line->line.startsWith("data:")).map(line->line.substring(5).trim()).takeWhile(data->!data.equals("[DONE]")).forEach(data->{
        JsonNode choice;
        try{choice=mapper.readTree(data).path("choices").path(0);}
        catch(Exception e){throw new IllegalStateException("Invalid streaming response from answer provider",e);}
        var reason=choice.path("finish_reason");
        if(!reason.isMissingNode()&&!reason.isNull())finish[0]=reason.asText();
        var delta=choice.path("delta");
        var piece=delta.path("content");
        var fragments=delta.path("tool_calls");
        List<Object> forwarded=List.of();
        if(fragments.isArray()&&fragments.size()>0){
          for(int i=0;i<fragments.size();i++)mergeToolCall(calls,fragments.get(i),i);
          forwarded=mapper.convertValue(fragments,new com.fasterxml.jackson.core.type.TypeReference<List<Object>>(){});
        }
        // The consumers run outside the parsing above: one that stops the answer must not be reported as a broken response.
        if(!piece.isMissingNode()&&!piece.isNull()&&!piece.asText().isEmpty()){content.append(piece.asText());text.accept(piece.asText());}
        if(!forwarded.isEmpty())toolCallDeltas.accept(forwarded);
      });
    }
    return new ToolCompletion(content.length()==0?null:content.toString(),new ArrayList<Object>(calls.values()),finish[0]);
  }
  @SuppressWarnings("unchecked")
  private static void mergeToolCall(Map<Integer,Map<String,Object>> calls,JsonNode fragment,int position) {
    var call=calls.computeIfAbsent(fragment.path("index").asInt(position),k->{
      var created=new LinkedHashMap<String,Object>();created.put("id",null);created.put("type","function");
      var function=new LinkedHashMap<String,Object>();function.put("name","");function.put("arguments","");created.put("function",function);return created;});
    var id=fragment.path("id");if(id.isTextual()&&!id.asText().isEmpty())call.put("id",id.asText());
    var type=fragment.path("type");if(type.isTextual()&&!type.asText().isEmpty())call.put("type",type.asText());
    var function=(Map<String,Object>)call.get("function");
    // A name is not sent in pieces, and some servers repeat it in every fragment: keep the first.
    var name=fragment.path("function").path("name");if(name.isTextual()&&function.get("name").toString().isEmpty())function.put("name",name.asText());
    var arguments=fragment.path("function").path("arguments");if(arguments.isTextual())function.put("arguments",function.get("arguments")+arguments.asText());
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
        .timeout(Duration.ofSeconds(c.timeoutSeconds())).header("Content-Type","application/json").header("User-Agent",OutboundUserAgent.VALUE);
    if(c.apiKey()!=null&&!c.apiKey().isBlank())request.header("Authorization","Bearer "+c.apiKey());
    if(c.headers()!=null)for(String h:c.headers().split("\\n")){int colon=h.indexOf(':');if(colon<=0)continue;String name=h.substring(0,colon).trim(),value=h.substring(colon+1).trim();if(name.equalsIgnoreCase("User-Agent"))request.setHeader(name,value);else request.header(name,value);}
    return request;
  }
}

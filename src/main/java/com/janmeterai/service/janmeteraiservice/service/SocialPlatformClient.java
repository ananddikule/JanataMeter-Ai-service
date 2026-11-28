package com.janmeterai.service.janmeteraiservice.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Official platform APIs only. No language model, scraping, or YouTube stream extraction. */
@Component
@ConditionalOnProperty(name="janmeter.social.enabled",havingValue="true")
public class SocialPlatformClient {
    private final ObjectMapper json;private final Environment env;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    public SocialPlatformClient(ObjectMapper json,Environment env){this.json=json;this.env=env;}
    public record Media(String type,String url,String thumbnailUrl,String videoId,String caption,Double durationSeconds,Integer width,Integer height){}
    public record Post(String id,String title,String description,String url,Instant publishedAt,List<Media> media){}
    public record Result(String accountId,List<Post> posts){}
    public static class Unavailable extends RuntimeException {
        final String status;
        Unavailable(String status,String message){super(message);this.status=status;}
    }
    public Result fetch(SocialSourceUrl source,String accountId){return switch(source.platform()){
        case "YOUTUBE"->youtube(source,accountId);case "INSTAGRAM"->instagram(source);case "FACEBOOK"->facebook(source);case "X"->x(source,accountId);
        default->throw new Unavailable("INVALID_URL","Unsupported platform");};}
    private String required(String name){String value=env.getProperty(name,"").trim();if(value.isEmpty())throw new Unavailable("NEEDS_CONFIGURATION","Configure "+name);return value;}
    private String graph(){String v=env.getProperty("janmeter.social.meta-version","v27.0");if(!v.matches("v\\d+\\.0"))throw new Unavailable("NEEDS_CONFIGURATION","Invalid Meta API version");return "https://graph.facebook.com/"+v+"/";}
    private Result youtube(SocialSourceUrl source,String cached){
        String key=required("janmeter.social.youtube-key"),base="https://www.googleapis.com/youtube/v3/";String uploads=cached;
        if(uploads==null||uploads.isBlank()){
            String filter=switch(source.kind()){case "channel"->"id";case "user"->"forUsername";default->"forHandle";};
            JsonNode channel=get(base+"channels",Map.of("part","contentDetails",filter,source.account(),"key",key),null).path("items").path(0);
            uploads=channel.path("contentDetails").path("relatedPlaylists").path("uploads").asText("");
            if(uploads.isBlank())throw new Unavailable("NOT_AVAILABLE","YouTube account was not found");
        }
        JsonNode entries=get(base+"playlistItems",Map.of("part","contentDetails","playlistId",uploads,"maxResults","20","key",key),null).path("items");
        List<String> ids=new ArrayList<>();for(JsonNode row:entries){String id=row.path("contentDetails").path("videoId").asText();if(id.matches("[A-Za-z0-9_-]{11}"))ids.add(id);}
        if(ids.isEmpty())return new Result(uploads,List.of());
        JsonNode videos=get(base+"videos",Map.of("part","snippet,contentDetails,status","id",String.join(",",ids),"key",key),null).path("items");
        List<Post> posts=new ArrayList<>();
        for(JsonNode v:videos){if(!v.path("status").path("embeddable").asBoolean()||!"public".equals(v.path("status").path("privacyStatus").asText()))continue;
            JsonNode snippet=v.path("snippet");String id=v.path("id").asText(),url="https://www.youtube.com/watch?v="+id;
            JsonNode thumbnail=snippet.path("thumbnails").path("high");double seconds=0;try{seconds=Duration.parse(v.path("contentDetails").path("duration").asText()).toSeconds();}catch(RuntimeException ignored){}
            posts.add(new Post(id,snippet.path("title").asText(),snippet.path("description").asText(),url,date(snippet.path("publishedAt").asText()),
                    List.of(new Media("YOUTUBE",url,thumbnail.path("url").asText(),id,null,seconds,null,null))));
        }
        return new Result(uploads,posts);
    }
    private Result instagram(SocialSourceUrl source){
        String token=required("janmeter.social.instagram-token"),owner=required("janmeter.social.instagram-account-id");
        if(!owner.matches("[0-9]+"))throw new Unavailable("NEEDS_CONFIGURATION","Instagram account ID must be numeric");
        String fields="business_discovery.username("+source.account()+"){id,media.limit(20){id,caption,media_type,media_url,permalink,timestamp,thumbnail_url,children{id,media_type,media_url,thumbnail_url}}}";
        JsonNode result=get(graph()+owner,Map.of("fields",fields),token).path("business_discovery");List<Post> posts=new ArrayList<>();
        for(JsonNode row:result.path("media").path("data")){
            List<Media> media=new ArrayList<>();if("CAROUSEL_ALBUM".equals(row.path("media_type").asText()))for(JsonNode child:row.path("children").path("data"))addInstagramMedia(media,child);
            else addInstagramMedia(media,row);
            if(media.isEmpty())media.add(new Media("LINK",row.path("permalink").asText(),row.path("thumbnail_url").asText(),null,null,null,null,null));
            posts.add(new Post(row.path("id").asText(),"Instagram",row.path("caption").asText(),row.path("permalink").asText(),date(row.path("timestamp").asText()),media));
        }
        return new Result(result.path("id").asText(),posts);
    }
    private void addInstagramMedia(List<Media> media,JsonNode row){String url=row.path("media_url").asText("");if(url.isBlank())return;boolean video="VIDEO".equals(row.path("media_type").asText());media.add(new Media(video?"VIDEO":"IMAGE",url,video?row.path("thumbnail_url").asText():url,null,null,null,null,null));}
    private Result facebook(SocialSourceUrl source){
        String token=required("janmeter.social.facebook-token");
        JsonNode page=get(graph()+source.account(),Map.of("fields","id"),token);String id=page.path("id").asText();if(!id.matches("[0-9]+"))throw new Unavailable("NOT_AVAILABLE","Facebook Page is not accessible");
        JsonNode rows=get(graph()+id+"/posts",Map.of("limit","20","fields","id,message,created_time,permalink_url,attachments{media_type,media,url,subattachments}"),token).path("data");
        List<Post> posts=new ArrayList<>();for(JsonNode row:rows){List<Media> media=new ArrayList<>();
            for(JsonNode a:row.path("attachments").path("data")){JsonNode children=a.path("subattachments").path("data");if(children.isArray())for(JsonNode child:children)addFacebookMedia(media,child);else addFacebookMedia(media,a);}
            String url=row.path("permalink_url").asText();if(media.isEmpty())media.add(new Media("LINK",url,null,null,null,null,null,null));
            posts.add(new Post(row.path("id").asText(),"Facebook",row.path("message").asText(),url,date(row.path("created_time").asText()),media));}
        return new Result(id,posts);
    }
    private void addFacebookMedia(List<Media> media,JsonNode row){
        JsonNode image=row.path("media").path("image");String poster=image.path("src").asText("");String video=row.path("media").path("source").asText("");
        boolean isVideo=row.path("media_type").asText().contains("video");String type=isVideo?(video.isBlank()?"LINK":"VIDEO"):"IMAGE";
        String url=isVideo?(video.isBlank()?row.path("url").asText():video):poster;
        if(!url.isBlank())media.add(new Media(type,url,poster,null,null,null,image.path("width").asInt(0),image.path("height").asInt(0)));
    }
    private Result x(SocialSourceUrl source,String cached){
        String token=required("janmeter.social.x-token"),base="https://api.x.com/2/",id=cached;
        if(id==null||!id.matches("[0-9]+"))id=get(base+"users/by/username/"+source.account(),Map.of(),token).path("data").path("id").asText();
        if(!id.matches("[0-9]+"))throw new Unavailable("NOT_AVAILABLE","X account was not found");
        JsonNode result=get(base+"users/"+id+"/tweets",Map.of("max_results","20","exclude","retweets,replies","tweet.fields","created_at,attachments","expansions","attachments.media_keys","media.fields","type,url,preview_image_url,variants,width,height,duration_ms"),token);
        Map<String,JsonNode> attachments=new HashMap<>();for(JsonNode m:result.path("includes").path("media"))attachments.put(m.path("media_key").asText(),m);
        List<Post> posts=new ArrayList<>();for(JsonNode row:result.path("data")){List<Media> media=new ArrayList<>();String url="https://x.com/"+source.account()+"/status/"+row.path("id").asText();
            for(JsonNode key:row.path("attachments").path("media_keys")){JsonNode m=attachments.get(key.asText());if(m==null)continue;boolean photo="photo".equals(m.path("type").asText());String direct=m.path("url").asText("");
                if(!photo){long best=-1;for(JsonNode v:m.path("variants")){long bitrate=v.path("bit_rate").asLong();if("video/mp4".equals(v.path("content_type").asText())&&bitrate>best&&bitrate<=2500000){direct=v.path("url").asText();best=bitrate;}}}
                media.add(new Media(direct.isBlank()?"LINK":photo?"IMAGE":"VIDEO",direct.isBlank()?url:direct,photo?direct:m.path("preview_image_url").asText(),null,null,m.path("duration_ms").asDouble()/1000,m.path("width").asInt(),m.path("height").asInt()));}
            if(media.isEmpty())media.add(new Media("LINK",url,null,null,null,null,null,null));
            posts.add(new Post(row.path("id").asText(),"X",row.path("text").asText(),url,date(row.path("created_at").asText()),media));}
        return new Result(id,posts);
    }
    private Instant date(String raw){try{return Instant.parse(raw);}catch(RuntimeException ignored){try{return OffsetDateTime.parse(raw,java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXX")).toInstant();}catch(RuntimeException e){throw new Unavailable("RETRY","Platform returned an invalid publication time");}}}
    private JsonNode get(String endpoint,Map<String,String> params,String token){
        String query=params.entrySet().stream().map(e->encode(e.getKey())+"="+encode(e.getValue())).collect(java.util.stream.Collectors.joining("&"));
        HttpRequest.Builder request=HttpRequest.newBuilder(URI.create(endpoint+(query.isEmpty()?"":"?"+query))).timeout(Duration.ofSeconds(25)).header("Accept","application/json").GET();
        if(token!=null)request.header("Authorization","Bearer "+token);
        try{HttpResponse<java.io.InputStream> response=http.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var body=response.body()){
                if(response.statusCode()==429)throw new Unavailable("RATE_LIMITED","Platform rate limit reached; automatic retry scheduled");
                if(response.statusCode()==401||response.statusCode()==403)throw new Unavailable("ACCESS_REQUIRED","Platform credentials, access permissions, or quota need attention");
                if(response.statusCode()==404)throw new Unavailable("NOT_AVAILABLE","Account or post is no longer available");
                if(response.statusCode()!=200)throw new Unavailable("RETRY","Platform temporarily unavailable (HTTP "+response.statusCode()+")");
                byte[] bytes=body.readNBytes(3*1024*1024+1);if(bytes.length>3*1024*1024)throw new Unavailable("RETRY","Platform response exceeds the size limit");
                return json.readTree(bytes);
            }
        }catch(Unavailable e){throw e;}catch(InterruptedException e){Thread.currentThread().interrupt();throw new Unavailable("RETRY","Request interrupted");}
        catch(Exception e){throw new Unavailable("RETRY","Platform connection timed out or returned invalid data");}
    }
    private String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
}

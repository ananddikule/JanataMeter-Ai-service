package com.janmeterai.service.janmeteraiservice.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
@ConditionalOnProperty(name="janmeter.feed.worker.enabled",havingValue="true")
public class PreparedFeedWorker {
    private static final Logger log=LoggerFactory.getLogger(PreparedFeedWorker.class);
    private final JdbcTemplate jdbc;private final StringRedisTemplate redis;private final TransactionTemplate tx;private final ObjectMapper json;
    public PreparedFeedWorker(JdbcTemplate jdbc,StringRedisTemplate redis,TransactionTemplate tx,ObjectMapper json){this.jdbc=jdbc;this.redis=redis;this.tx=tx;this.json=json;}

    // PostgreSQL transaction locks coordinate every worker pod, including when Redis is unavailable.
    @Scheduled(initialDelayString="30s",fixedDelayString="${janmeter.feed.catalog-delay:10m}")
    public void rebuild(){
        rebuildCatalog();
    }
    private boolean rebuildCatalog(){
        boolean[] acquired={false};
        try{tx.executeWithoutResult(status->{
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(7419301)",Boolean.class)))return;
            acquired[0]=true;
            jdbc.execute("""
                INSERT INTO janmeter_feed_catalog(feed_id,item,assemblies,parliaments,states,locations)
                SELECT feed_id,item,assemblies,parliaments,states,locations FROM janmeter_feed_content_v2
                ON CONFLICT(feed_id) DO UPDATE SET item=EXCLUDED.item,assemblies=EXCLUDED.assemblies,
                parliaments=EXCLUDED.parliaments,states=EXCLUDED.states,locations=EXCLUDED.locations,updated_at=CURRENT_TIMESTAMP
                """);
            jdbc.execute("DELETE FROM janmeter_feed_catalog WHERE updated_at<CURRENT_TIMESTAMP");
        });return acquired[0];}catch(RuntimeException e){log.warn("Feed preparation could not complete ({}); the last prepared feed remains available",e.getClass().getSimpleName());return false;}
    }

    public void requestRebuild(){try{redis.opsForValue().set("feed:v2:dirty","1",Duration.ofHours(1));}catch(RuntimeException ignored){}}
    @Scheduled(initialDelayString="45s",fixedDelayString="15s")
    public void refreshChanged(){try{if(Boolean.TRUE.equals(redis.delete("feed:v2:dirty"))){if(rebuildCatalog())redis.opsForValue().increment("feed:v2:catalog-generation");else requestRebuild();}}catch(RuntimeException ignored){}}

    @Scheduled(initialDelayString="60s",fixedDelayString="${janmeter.feed.snapshot-delay:1m}")
    public void warmUsers(){
        try{tx.executeWithoutResult(status->{
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(7419302)",Boolean.class)))return;
            String saved=redis.opsForValue().get("feed:v2:warm-cursor");long after=saved==null?0:Long.parseLong(saved);
            var ids=jdbc.queryForList("SELECT id FROM januser WHERE id>? ORDER BY id LIMIT 50",Long.class,after);
            for(long id:ids)warm(id);
            redis.opsForValue().set("feed:v2:warm-cursor",ids.isEmpty()?"0":ids.getLast().toString());
        });}catch(RuntimeException e){log.warn("Feed snapshot warming deferred ({})",e.getClass().getSimpleName());}
    }
    public void warm(long userId){
        String scope=jdbc.queryForObject("SELECT md5(concat_ws('|',assembly_constituency_id,parliament_constituency_id,vtc_name,district_name,state_name)) FROM januser WHERE id=?",String.class,userId);
        String generation=redis.opsForValue().get("feed:v2:catalog-generation");if(generation==null||generation.isBlank())generation="0";
        var rows=jdbc.query("SELECT item::text FROM janmeter_feed_for_user(?)",(rs,n)->json.readTree(rs.getString(1)),userId);
        if(rows.isEmpty())return;
        // Engagement influences ordering within a geographic tier; it can never move national content ahead of local content.
        java.util.Map<String,java.util.Map<String,Double>> signals=new java.util.HashMap<>();
        for(String type:java.util.List.of("profile","work","social")){
            signals.put("affinity:"+type,scores("feed:affinity:"+userId+":"+type));
            signals.put("trending:"+type,scores("feed:trending:"+type));
        }
        var recent=scores("feed:recent:"+userId);
        for(var row:rows){
            String type=row.path("type").asText().toLowerCase();String id=row.path("entityId").asText();
            double affinity=signals.getOrDefault("affinity:"+type,java.util.Map.of()).getOrDefault(id,0d);
            double trending=signals.getOrDefault("trending:"+type,java.util.Map.of()).getOrDefault(id,0d);
            double seenAt=recent.getOrDefault(row.path("type").asText()+":"+id,0d);
            double seenPenalty=System.currentTimeMillis()-seenAt<Duration.ofHours(6).toMillis()?15:0;
            ((tools.jackson.databind.node.ObjectNode)row).put("rankingScore",Math.max(0,row.path("rankingScore").asDouble()+
                    Math.max(-20,Math.min(20,affinity))+Math.min(20,trending)-seenPenalty));
        }
        String payload=json.writeValueAsString(rows);String version;
        try{version=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8))).substring(0,24);}catch(Exception e){throw new IllegalStateException(e);}
        String prefix="feed:v2:user:"+userId+":"+scope+":"+generation+":";
        redis.opsForValue().set(prefix+version,payload,Duration.ofHours(24));
        redis.opsForValue().set(prefix+"latest",version,Duration.ofMinutes(15));
    }
    private java.util.Map<String,Double> scores(String key){
        java.util.Map<String,Double> result=new java.util.HashMap<>();
        var values=redis.opsForZSet().reverseRangeWithScores(key,0,1999);
        if(values!=null)for(var value:values)if(value.getValue()!=null&&value.getScore()!=null)result.put(value.getValue(),value.getScore());
        return result;
    }
}

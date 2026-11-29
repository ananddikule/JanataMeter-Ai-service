package com.janmeterai.service.janmeteraiservice.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;import org.slf4j.LoggerFactory;

@Service
@ConditionalOnProperty(name="janmeter.social.enabled",havingValue="true")
public class SocialFeedWorker {
    private static final Logger log=LoggerFactory.getLogger(SocialFeedWorker.class);
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final KafkaTemplate<String,String> kafka;
    private final SocialPlatformClient platforms;private final ObjectMapper json;private final Environment env;private final ObjectProvider<PreparedFeedWorker> feed;
    public SocialFeedWorker(JdbcTemplate jdbc,TransactionTemplate tx,KafkaTemplate<String,String> kafka,SocialPlatformClient platforms,ObjectMapper json,Environment env,ObjectProvider<PreparedFeedWorker> feed){this.jdbc=jdbc;this.tx=tx;this.kafka=kafka;this.platforms=platforms;this.json=json;this.env=env;this.feed=feed;}
    record Job(long id,String token){}
    record Source(long id,String platform,String url,String accountId,int attempts){}

    @Scheduled(initialDelayString="45s",fixedDelayString="${janmeter.social.discovery-delay:5m}")
    public void discover(){try{tx.executeWithoutResult(status->{
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(7419303)",Boolean.class)))return;
        jdbc.execute("""
            INSERT INTO janmeter_social_source(politician_id,platform,profile_url)
            SELECT p.id,v.platform,BTRIM(v.url) FROM janmeter_politician_profile p
            CROSS JOIN LATERAL (VALUES ('YOUTUBE',p.youtube_url),('INSTAGRAM',p.instagram_url),('FACEBOOK',p.facebook_url),('X',p.twitter_url)) v(platform,url)
            WHERE p.active AND NULLIF(BTRIM(v.url),'') IS NOT NULL
              AND UPPER(BTRIM(v.url)) NOT IN ('NA','N/A','NONE','NULL','-')
            ON CONFLICT(politician_id,platform) DO UPDATE SET profile_url=EXCLUDED.profile_url,active=TRUE,
            account_id=NULL,status='PENDING',last_error=NULL,attempts=0,lease_token=NULL,lease_until=NULL,next_sync_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP
            WHERE janmeter_social_source.profile_url<>EXCLUDED.profile_url OR NOT janmeter_social_source.active
            """);
        jdbc.execute("""
            UPDATE janmeter_social_source s SET active=FALSE,lease_token=NULL,lease_until=NULL,status='DISABLED'
            WHERE s.active AND NOT EXISTS(SELECT 1 FROM janmeter_politician_profile p WHERE p.id=s.politician_id AND p.active
            AND NULLIF(BTRIM(CASE s.platform WHEN 'YOUTUBE' THEN p.youtube_url WHEN 'INSTAGRAM' THEN p.instagram_url WHEN 'FACEBOOK' THEN p.facebook_url ELSE p.twitter_url END),'')=s.profile_url)
            """);
        var discovered=jdbc.query("SELECT id,platform,profile_url,account_id,attempts FROM janmeter_social_source WHERE active",(rs,n)->new Source(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5)));
        for(Source source:discovered)try{SocialSourceUrl.parse(source.platform(),source.url());}catch(IllegalArgumentException invalid){jdbc.update("UPDATE janmeter_social_source SET active=FALSE,status='INVALID_URL',last_error=?,lease_token=NULL,lease_until=NULL WHERE id=?",invalid.getMessage(),source.id());}
        jdbc.execute("DELETE FROM janmeter_social_post WHERE source_id IN(SELECT id FROM janmeter_social_source WHERE NOT active OR status='PENDING')");
        jdbc.execute("DELETE FROM janmeter_social_post WHERE fetched_at<CURRENT_TIMESTAMP-INTERVAL '30 days'");
        jdbc.execute("DELETE FROM janmeter_social_daily_budget WHERE budget_date<CURRENT_DATE-7");
    });}catch(RuntimeException e){log.warn("Social source discovery deferred ({})",e.getClass().getSimpleName());}}

    @Scheduled(initialDelayString="60s",fixedDelayString="${janmeter.social.queue-delay:1m}")
    public void enqueue(){try{
        var jobs=tx.execute(status->{
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(7419304)",Boolean.class)))return List.<Job>of();
            List<Job> result=new ArrayList<>();
            var sources=jdbc.query("SELECT id,platform,profile_url,account_id,attempts FROM janmeter_social_source WHERE active AND next_sync_at<=CURRENT_TIMESTAMP AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP) ORDER BY next_sync_at,id LIMIT 5 FOR UPDATE SKIP LOCKED",(rs,n)->new Source(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5)));
            for(Source s:sources){
                try{SocialSourceUrl.parse(s.platform(),s.url());}catch(IllegalArgumentException e){jdbc.update("UPDATE janmeter_social_source SET status='INVALID_URL',last_error=?,next_sync_at=CURRENT_TIMESTAMP+INTERVAL '1 day' WHERE id=?",e.getMessage(),s.id());continue;}
                int budget=Math.max(0,env.getProperty("janmeter.social.daily-source-limit",Integer.class,200));
                jdbc.update("INSERT INTO janmeter_social_daily_budget(platform,budget_date) VALUES(?,(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date) ON CONFLICT DO NOTHING",s.platform());
                int used=jdbc.update("UPDATE janmeter_social_daily_budget SET used=used+1 WHERE platform=? AND budget_date=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date AND used<?",s.platform(),budget);
                if(used==0){jdbc.update("UPDATE janmeter_social_source SET status='BUDGET_WAIT',last_error='Daily sync budget reached',next_sync_at=CURRENT_TIMESTAMP+INTERVAL '1 hour' WHERE id=?",s.id());continue;}
                String token=UUID.randomUUID().toString();jdbc.update("UPDATE janmeter_social_source SET status='QUEUED',lease_token=?,lease_until=CURRENT_TIMESTAMP+INTERVAL '15 minutes' WHERE id=?",token,s.id());result.add(new Job(s.id(),token));
            }return result;
        });
        if(jobs!=null)for(Job job:jobs){try{kafka.send(topic(),Long.toString(job.id()),json.writeValueAsString(job)).get(10,TimeUnit.SECONDS);}catch(Exception e){jdbc.update("UPDATE janmeter_social_source SET status='RETRY',last_error='Queue unavailable; retry scheduled',lease_until=NULL,lease_token=NULL,next_sync_at=CURRENT_TIMESTAMP+INTERVAL '5 minutes' WHERE id=? AND lease_token=?",job.id(),job.token());}}
    }catch(RuntimeException e){log.warn("Social sync queue deferred ({})",e.getClass().getSimpleName());}}

    @KafkaListener(topics="${janmeter.social.topic:janmeter.social.sync.v1}",groupId="janmeter-social-sync-v1",properties={"max.poll.records=1","max.poll.interval.ms=600000"})
    public void consume(String payload){
        Job job=json.readValue(payload,Job.class);
        if(jdbc.update("UPDATE janmeter_social_source SET status='FETCHING' WHERE id=? AND lease_token=? AND status='QUEUED' AND active",job.id(),job.token())==0)return;
        Source s=jdbc.queryForObject("SELECT id,platform,profile_url,account_id,attempts FROM janmeter_social_source WHERE id=?",(rs,n)->new Source(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5)),job.id());
        try{
            var result=platforms.fetch(SocialSourceUrl.parse(s.platform(),s.url()),s.accountId());
            tx.executeWithoutResult(status->{
                var owner=jdbc.queryForList("SELECT id FROM janmeter_social_source WHERE id=? AND lease_token=? AND active FOR UPDATE",Long.class,job.id(),job.token());if(owner.isEmpty())return;
                // Each successful refresh replaces the small recent window: removed/private media disappear automatically.
                jdbc.update("UPDATE janmeter_social_post SET active=FALSE WHERE source_id=?",s.id());
                for(var post:result.posts()){
                    if(post.id()==null||post.id().isBlank()||post.media().isEmpty()||post.publishedAt().isBefore(Instant.now().minus(Duration.ofDays(30))))continue;
                    jdbc.update("""
                        INSERT INTO janmeter_social_post(source_id,external_id,title,description,original_url,media,published_at)
                        VALUES(?,?,?,?,?,?::jsonb,?) ON CONFLICT(source_id,external_id) DO UPDATE SET title=EXCLUDED.title,
                        description=EXCLUDED.description,original_url=EXCLUDED.original_url,media=EXCLUDED.media,
                        published_at=EXCLUDED.published_at,fetched_at=CURRENT_TIMESTAMP,active=TRUE
                        """,s.id(),post.id(),post.title(),post.description(),post.url(),json.writeValueAsString(post.media()),java.sql.Timestamp.from(post.publishedAt()));
                }
                jdbc.update("UPDATE janmeter_social_source SET account_id=?,status=?,last_error=NULL,last_synced_at=CURRENT_TIMESTAMP,next_sync_at=CURRENT_TIMESTAMP+INTERVAL '6 hours',lease_until=NULL,lease_token=NULL,attempts=0 WHERE id=?",result.accountId(),result.posts().isEmpty()?"EMPTY":"READY",s.id());
            });
            feed.ifAvailable(PreparedFeedWorker::requestRebuild);
        }catch(RuntimeException e){
            String state=e instanceof SocialPlatformClient.Unavailable u?u.status:"RETRY";
            String message=e instanceof SocialPlatformClient.Unavailable?e.getMessage():"Sync failed; automatic retry scheduled";
            long seconds=switch(state){case "NEEDS_CONFIGURATION","ACCESS_REQUIRED","NOT_AVAILABLE"->21600;case "RATE_LIMITED"->3600;default->Math.min(3600,60L*(1L<<Math.min(6,s.attempts())));};
            jdbc.update("UPDATE janmeter_social_source SET status=?,last_error=?,attempts=attempts+1,next_sync_at=CURRENT_TIMESTAMP+(? * INTERVAL '1 second'),lease_until=NULL,lease_token=NULL WHERE id=? AND lease_token=?",state,message,seconds,s.id(),job.token());
        }
    }
    private String topic(){return env.getProperty("janmeter.social.topic","janmeter.social.sync.v1");}
}

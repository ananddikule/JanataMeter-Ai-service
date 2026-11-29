package com.janmeterai.service.janmeteraiservice.service;

import java.net.URI;
import java.util.*;

/** URLs identify accounts only. They are never used as HTTP destinations by the worker. */
public record SocialSourceUrl(String platform,String account,String kind) {
    public static SocialSourceUrl parse(String platform,String raw){
        try{
            String value=raw.trim();if(!value.matches("(?i)^https?://.*"))value="https://"+value;
            URI uri=URI.create(value);String host=Optional.ofNullable(uri.getHost()).orElse("").toLowerCase(Locale.ROOT).replaceFirst("^(www|m)\\.","");
            if(!"https".equalsIgnoreCase(uri.getScheme())&&!"http".equalsIgnoreCase(uri.getScheme()))throw new IllegalArgumentException();
            if(uri.getUserInfo()!=null||uri.getPort()!=-1)throw new IllegalArgumentException();
            List<String> parts=Arrays.stream(uri.getPath().split("/")).filter(s->!s.isBlank()).toList();
            String account=parts.isEmpty()?"":parts.getFirst(),kind="username";
            switch(platform){
                case "YOUTUBE" -> {if(!host.equals("youtube.com"))throw new IllegalArgumentException();
                    if(account.startsWith("@")){account=account.substring(1);kind="handle";}
                    else if((account.equals("channel")||account.equals("user"))&&parts.size()==2){kind=account;account=parts.get(1);}
                    else throw new IllegalArgumentException();}
                case "INSTAGRAM" -> {if(!host.equals("instagram.com")||parts.size()!=1||Set.of("p","reel","reels","stories","explore").contains(account))throw new IllegalArgumentException();}
                case "FACEBOOK" -> {if(!host.equals("facebook.com"))throw new IllegalArgumentException();
                    if(account.equals("profile.php")){account=Arrays.stream(Optional.ofNullable(uri.getQuery()).orElse("").split("&")).filter(s->s.startsWith("id=")).map(s->s.substring(3)).findFirst().orElse("");}
                    else if(parts.size()!=1)throw new IllegalArgumentException();}
                case "X" -> {if(!Set.of("x.com","twitter.com").contains(host)||parts.size()!=1||Set.of("home","search","intent","share","i").contains(account))throw new IllegalArgumentException();}
                default -> throw new IllegalArgumentException();
            }
            if(!account.matches("[\\p{L}\\p{N}_.-]{1,100}"))throw new IllegalArgumentException();
            return new SocialSourceUrl(platform,account,kind);
        }catch(RuntimeException e){throw new IllegalArgumentException("Use a supported public account URL for "+platform);}
    }
}

package com.arihant.ncd;
import com.arihant.ncd.config.ApiException;
import com.arihant.ncd.config.*;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;

@RestController
public class NcdApi {
 private final OrderService service; private final DeclineRecorder declineRecorder; private final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(NcdApi.class); private final com.fasterxml.jackson.databind.ObjectMapper logMapper=new com.fasterxml.jackson.databind.ObjectMapper(); private final String adminKey;
 public NcdApi(OrderService service, DeclineRecorder declineRecorder,@Value("${app.security.admin-api-key:local-admin-key-change-me}") String adminKey){this.service=service;this.declineRecorder=declineRecorder;this.adminKey=adminKey;}
 private void admin(String key){if(key==null||!MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),adminKey.getBytes(StandardCharsets.UTF_8)))throw new ApiException(HttpStatus.UNAUTHORIZED,"invalid_admin_key");}
 private void logApplication(Map<String,Object> event){try{log.info("{}",logMapper.writeValueAsString(event));}catch(Exception ignored){log.info("application_outcome {}",event);}}
 @PostMapping("/clients") ResponseEntity<?> createClient(@RequestHeader(value="X-Admin-Key",required=false) String key,@Valid @RequestBody ClientRequest r){admin(key);service.createClient(r);return ResponseEntity.status(201).body(Map.of("client_code",r.client_code(),"category",r.category(),"pan_masked",service.maskedPan(r.client_code())));}
 @PostMapping("/auth/token") Map<String,String> token(@RequestBody Map<String,String> r){return Map.of("access_token",service.token(r.get("client_code")),"token_type","Bearer");}
 @PostMapping("/issues") ResponseEntity<?> createIssue(@RequestHeader(value="X-Admin-Key",required=false) String key,@Valid @RequestBody IssueRequest r){admin(key);return ResponseEntity.status(201).body(service.createIssue(r));}
 @PostMapping("/issues/{id}/applications") ResponseEntity<?> apply(@PathVariable UUID id,@RequestHeader("Idempotency-Key") String idem,Authentication auth,HttpServletRequest servletRequest,@Valid @RequestBody ApplicationRequest r){if(idem.isBlank()||idem.length()>200)throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"invalid_idempotency_key");OrderService.Result result;
  try { result=service.apply(id,auth.getName(),idem,r); }
  catch (ApiException ex) { declineRecorder.record(id, ex.getReason()); logApplication(Map.of("event","application_outcome","request_id",servletRequest.getAttribute("requestId") == null ? servletRequest.getHeader("X-Request-Id") : servletRequest.getAttribute("requestId"),"issue_id",id.toString(),"client_code",auth.getName(),"outcome","declined","reason",ex.getReason())); throw ex; }
  if(result.replay()) declineRecorder.record(id, "idempotent_replay");
  logApplication(Map.of("event","application_outcome","request_id",servletRequest.getAttribute("requestId") == null ? servletRequest.getHeader("X-Request-Id") : servletRequest.getAttribute("requestId"),"issue_id",id.toString(),"client_code",auth.getName(),"application_id",String.valueOf(result.body().get("application_id")),"outcome",result.replay()?"idempotent_replay":"accepted","units",result.body().get("total_units")));
  return ResponseEntity.status(result.replay()?200:201).header("Idempotent-Replay",String.valueOf(result.replay())).body(result.body());}
 @PostMapping("/applications/{id}/withdraw") Map<String,Object> withdraw(@PathVariable UUID id,Authentication auth){return service.withdraw(id,auth.getName());}
 @PostMapping("/issues/{id}/close") Map<String,Object> close(@PathVariable UUID id,@RequestHeader(value="X-Admin-Key",required=false) String key){admin(key);return service.close(id);}
 @GetMapping("/issues/{id}") Map<String,Object> state(@PathVariable UUID id){return service.state(id);}
 @GetMapping("/healthz") Map<String,String> health(){return Map.of("status","ok");}
 @GetMapping("/readyz") ResponseEntity<?> ready(){try{service.ping();return ResponseEntity.ok(Map.of("status","ready"));}catch(Exception e){return ResponseEntity.status(503).body(Map.of("status","not_ready"));}}
 @GetMapping(value="/metrics",produces="text/plain") String metrics(){return service.metrics();}
 public record ClientRequest(@NotBlank @Size(max=32) String client_code,@NotBlank @Pattern(regexp="[A-Z]{5}[0-9]{4}[A-Z]") String pan,@Pattern(regexp="I|II|III|IV") String category){}
 public record SeriesRequest(@NotBlank String code,@Min(1) int tenor_months,@Min(0) int coupon_bps,@Pattern(regexp="annual|monthly") String frequency,@Min(0) long cap_units){}
 public record CategoryRequest(@Pattern(regexp="I|II|III|IV") String code,@Min(0) long quota_units,Long per_pan_limit_paise){}
 public record IssueRequest(@NotBlank String name,@Min(1) long face_value_paise,@Min(1) int min_units,@NotEmpty List<@Valid SeriesRequest> series,@NotEmpty List<@Valid CategoryRequest> categories){}
 public record LineRequest(@NotBlank String series,@Min(1) long units){}
 public record ApplicationRequest(@NotEmpty List<@Valid LineRequest> lines){}
}

@Service
class OrderService {
 private final JdbcTemplate db; private final PanHasher hasher; private final SecurityConfig.TokenService tokens; private final io.micrometer.prometheusmetrics.PrometheusMeterRegistry prometheus;
 OrderService(JdbcTemplate db,PanHasher hasher,SecurityConfig.TokenService tokens,io.micrometer.prometheusmetrics.PrometheusMeterRegistry prometheus){this.db=db;this.hasher=hasher;this.tokens=tokens;this.prometheus=prometheus;}
 void createClient(NcdApi.ClientRequest r){String pan=r.pan().toUpperCase();db.update("insert into clients(client_code,pan_hash,category,masked_pan) values(?,?,?,?)",r.client_code(),hasher.hash(pan),r.category(),hasher.mask(pan));}
 String maskedPan(String code){return db.queryForObject("select masked_pan from clients where client_code=?",String.class,code);}
 String token(String code){List<String> found=db.query("select client_code from clients where client_code=?",(rs,n)->rs.getString(1),code);if(found.isEmpty())throw new ApiException(HttpStatus.UNAUTHORIZED,"unknown_client");return tokens.issue(code);}
 @Transactional Map<String,Object> createIssue(NcdApi.IssueRequest r){if(r.series().stream().map(NcdApi.SeriesRequest::code).distinct().count()!=r.series().size()||r.categories().stream().map(NcdApi.CategoryRequest::code).distinct().count()!=r.categories().size())throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"duplicate_code");UUID id=UUID.randomUUID();db.update("insert into issues(id,name,face_value_paise,min_units,status) values(?,?,?,?,'OPEN')",id,r.name(),r.face_value_paise(),r.min_units());for(var c:r.categories())db.update("insert into issue_categories(issue_id,category,quota_units,per_pan_limit_paise) values(?,?,?,?)",id,c.code(),c.quota_units(),c.per_pan_limit_paise());for(var s:r.series())db.update("insert into issue_series(issue_id,code,tenor_months,coupon_bps,frequency,cap_units) values(?,?,?,?,?,?)",id,s.code(),s.tenor_months(),s.coupon_bps(),s.frequency(),s.cap_units());db.update("insert into issue_sequence_counters(issue_id,next_sequence_no) values(?,1)",id);return state(id);}
 record Result(Map<String,Object> body,boolean replay){}
 @Transactional
 Result apply(UUID issue,String client,String idem,NcdApi.ApplicationRequest req){
  String panHash;String category;String panMasked;
  var who=db.query("select pan_hash,category from clients where client_code=?",(rs,n)->new String[]{rs.getString(1),rs.getString(2)},client);
  if(who.isEmpty())throw new ApiException(HttpStatus.UNAUTHORIZED,"unknown_client");panHash=who.get(0)[0];category=who.get(0)[1];
  List<NcdApi.LineRequest> lines=req.lines().stream().sorted(Comparator.comparing(NcdApi.LineRequest::series)).toList();if(lines.stream().map(NcdApi.LineRequest::series).distinct().count()!=lines.size())throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"duplicate_series");
  db.query("select id from issues where id=? for share",(org.springframework.jdbc.core.RowCallbackHandler)(rs)->{},issue);if(!exists("select 1 from issues where id=?",issue))throw new ApiException(HttpStatus.NOT_FOUND,"issue_not_found");
  // Serialize requests sharing the same idempotency scope before checking the record.
  // The transaction-scoped advisory lock is released automatically on commit/rollback.
  String idempotencyScope = issue + ":" + client + ":" + idem;
  db.query("select pg_advisory_xact_lock(hashtextextended(?, 0))", (org.springframework.jdbc.core.RowCallbackHandler) rs -> {}, idempotencyScope);
  long total=0;for(var l:lines)total=Math.addExact(total,l.units());if(total<db.queryForObject("select min_units from issues where id=?",Integer.class,issue))throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"below_minimum");
  String canonical=lines.stream().map(l->l.series()+":"+l.units()).collect(Collectors.joining("|"));String hash=sha(canonical);
  List<Map<String,Object>> prior=db.queryForList("select request_hash,response_body::text from idempotency_records where issue_id=? and client_code=? and idempotency_key=?",issue,client,idem);
  if(!prior.isEmpty()){if(!hash.equals(prior.get(0).get("request_hash")))throw new ApiException(HttpStatus.CONFLICT,"idempotency_conflict");String json=(String)prior.get(0).get("response_body");try{return new Result(new com.fasterxml.jackson.databind.ObjectMapper().readValue(json,Map.class),true);}catch(Exception e){throw new IllegalStateException(e);}}
  String status=db.queryForObject("select status from issues where id=?",String.class,issue);if(!"OPEN".equals(status))throw new ApiException(HttpStatus.CONFLICT,"issue_closed");
  db.query("select category from issue_categories where issue_id=? and category=? for update",(rs)->{},issue,category);if(!exists("select 1 from issue_categories where issue_id=? and category=?",issue,category))throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"category_not_configured");
  if("IV".equals(category)){
   db.update("insert into pan_allocations(issue_id,pan_hash,allocated_amount_paise) values(?,?,0) on conflict do nothing",issue,panHash);
   db.query("select pan_hash from pan_allocations where issue_id=? and pan_hash=? for update",(rs)->{},issue,panHash);
  }
  for(var l:lines){int n=db.query("select code from issue_series where issue_id=? and code=? for update",(rs)->{int x=0;while(rs.next())x++;return x;},issue,l.series());if(n==0)throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"unknown_series");}
  long quota=db.queryForObject("select quota_units-accepted_units from issue_categories where issue_id=? and category=?",Long.class,issue,category);if(total>quota)throw new ApiException(HttpStatus.CONFLICT,"category_exhausted");
  for(var l:lines){long available=db.queryForObject("select cap_units-accepted_units from issue_series where issue_id=? and code=?",Long.class,issue,l.series());if(l.units()>available)throw new ApiException(HttpStatus.CONFLICT,"series_exhausted:"+l.series());}
  long amount=Math.multiplyExact(total,db.queryForObject("select face_value_paise from issues where id=?",Long.class,issue));
  if("IV".equals(category)){Long limit=db.queryForObject("select per_pan_limit_paise from issue_categories where issue_id=? and category=?",Long.class,issue,category);long allocated=db.queryForObject("select allocated_amount_paise from pan_allocations where issue_id=? and pan_hash=?",Long.class,issue,panHash);if(limit!=null&&amount>limit-allocated)throw new ApiException(HttpStatus.CONFLICT,"pan_limit_exceeded");db.update("update pan_allocations set allocated_amount_paise=allocated_amount_paise+? where issue_id=? and pan_hash=?",amount,issue,panHash);}
  db.update("update issue_categories set accepted_units=accepted_units+? where issue_id=? and category=?",total,issue,category);for(var l:lines)db.update("update issue_series set accepted_units=accepted_units+? where issue_id=? and code=?",l.units(),issue,l.series());
  long seq=db.queryForObject("select next_sequence_no from issue_sequence_counters where issue_id=? for update",Long.class,issue);db.update("update issue_sequence_counters set next_sequence_no=next_sequence_no+1 where issue_id=?",issue);
  UUID app=UUID.randomUUID();db.update("insert into applications(id,issue_id,client_code,pan_hash,category,sequence_no,total_units,amount_paise,status) values(?,?,?,?,?,?,?,?,'ACCEPTED')",app,issue,client,panHash,category,seq,total,amount);
  for(var l:lines)db.update("insert into application_lines(application_id,issue_id,series_code,units) values(?,?,?,?)",app,issue,l.series(),l.units());
  String masked=db.queryForObject("select masked_pan from clients where client_code=?",String.class,client);
  Map<String,Object> body=new LinkedHashMap<>();body.put("application_id",app.toString());body.put("issue_id",issue.toString());body.put("client_code",client);body.put("pan_masked",masked);body.put("category",category);body.put("lines",lines.stream().map(l->Map.of("series",l.series(),"units",l.units())).toList());body.put("total_units",total);body.put("amount_paise",amount);body.put("sequence_no",seq);body.put("status","accepted");
  try{String json=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);db.update("insert into idempotency_records(issue_id,client_code,idempotency_key,request_hash,application_id,response_body) values(?,?,?,?,?,?::jsonb)",issue,client,idem,hash,app,json);}catch(Exception e){throw new IllegalStateException(e);}
  return new Result(body,false);
 }
 @Transactional Map<String,Object> withdraw(UUID app,String client){var rows=db.query("select issue_id,category,pan_hash,total_units,amount_paise,status from applications where id=? and client_code=?",(rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),rs.getString(6)},app,client);if(rows.isEmpty())throw new ApiException(HttpStatus.NOT_FOUND,"application_not_found");Object[] a=rows.get(0);UUID issue=(UUID)a[0];db.query("select id from issues where id=? for share",rs->{},issue);if(!"OPEN".equals(db.queryForObject("select status from issues where id=?",String.class,issue)))throw new ApiException(HttpStatus.CONFLICT,"issue_closed");var locked=db.query("select status from applications where id=? for update",(rs,n)->rs.getString(1),app);if(!"ACCEPTED".equals(locked.get(0)))throw new ApiException(HttpStatus.CONFLICT,"already_withdrawn");String cat=(String)a[1],pan=(String)a[2];long units=(long)a[3],amount=(long)a[4];db.query("select category from issue_categories where issue_id=? and category=? for update",rs->{},issue,cat);if("IV".equals(cat))db.query("select pan_hash from pan_allocations where issue_id=? and pan_hash=? for update",rs->{},issue,pan);List<Object[]> ls=db.query("select series_code,units from application_lines where application_id=? order by series_code",(rs,n)->new Object[]{rs.getString(1),rs.getLong(2)},app);for(Object[] l:ls)db.query("select code from issue_series where issue_id=? and code=? for update",rs->{},issue,l[0]);db.update("update applications set status='WITHDRAWN',withdrawn_at=now() where id=?",app);db.update("update issue_categories set accepted_units=accepted_units-? where issue_id=? and category=?",units,issue,cat);for(Object[] l:ls)db.update("update issue_series set accepted_units=accepted_units-? where issue_id=? and code=?",l[1],issue,l[0]);if("IV".equals(cat))db.update("update pan_allocations set allocated_amount_paise=allocated_amount_paise-? where issue_id=? and pan_hash=?",amount,issue,pan);return Map.of("application_id",app.toString(),"status","withdrawn");}
 @Transactional Map<String,Object> close(UUID id){int n=db.update("update issues set status='CLOSED',closed_at=now() where id=? and status='OPEN'",id);if(n==0){if(!exists("select 1 from issues where id=?",id))throw new ApiException(HttpStatus.NOT_FOUND,"issue_not_found");}return Map.of("issue_id",id.toString(),"status","closed");}
 Map<String,Object> state(UUID id){if(!exists("select 1 from issues where id=?",id))throw new ApiException(HttpStatus.NOT_FOUND,"issue_not_found");Map<String,Object> out=new LinkedHashMap<>();out.put("id",id.toString());out.put("status",db.queryForObject("select status from issues where id=?",String.class,id).toLowerCase());out.put("categories",db.queryForList("select category as code,quota_units,accepted_units,(quota_units-accepted_units) as available_units from issue_categories where issue_id=? order by category",id));out.put("series",db.queryForList("select code,cap_units,accepted_units,(cap_units-accepted_units) as available_units from issue_series where issue_id=? order by code",id));return out;}
 void ping(){db.queryForObject("select 1",Integer.class);}
 String metrics(){
  StringBuilder b=new StringBuilder();
  b.append("# HELP ncd_applications_accepted_total Accepted applications, including later withdrawals.\n");
  b.append("# TYPE ncd_applications_accepted_total counter\n");
  for(Map<String,Object> r:db.queryForList("select i.name issue,a.category,count(*) c from applications a join issues i on i.id=a.issue_id group by i.name,a.category"))
   b.append("ncd_applications_accepted_total{issue=").append('"').append(prom((String)r.get("issue"))).append('"').append(",category=").append('"').append(r.get("category")).append('"').append("} ").append(r.get("c")).append('\n');
  b.append("# HELP ncd_applications_declined_total Declined application attempts by reason.\n");
  b.append("# TYPE ncd_applications_declined_total counter\n");
  for(Map<String,Object> r:db.queryForList("select i.name issue,d.reason,count(*) c from application_declines d join issues i on i.id=d.issue_id group by i.name,d.reason"))
   b.append("ncd_applications_declined_total{issue=").append('"').append(prom((String)r.get("issue"))).append('"').append(",reason=").append('"').append(prom((String)r.get("reason"))).append('"').append("} ").append(r.get("c")).append('\n');
  b.append("# HELP ncd_units_available Available category units.\n# TYPE ncd_units_available gauge\n");
  for(Map<String,Object> r:db.queryForList("select i.name issue,c.category,c.quota_units-c.accepted_units v from issue_categories c join issues i on i.id=c.issue_id"))
   b.append("ncd_units_available{issue=").append('"').append(prom((String)r.get("issue"))).append('"').append(",category=").append('"').append(r.get("category")).append('"').append("} ").append(r.get("v")).append('\n');
  b.append("# HELP ncd_series_units_available Available units in each series.\n# TYPE ncd_series_units_available gauge\n");
  for(Map<String,Object> r:db.queryForList("select i.name issue,s.code,s.cap_units-s.accepted_units v from issue_series s join issues i on i.id=s.issue_id"))
   b.append("ncd_series_units_available{issue=").append('"').append(prom((String)r.get("issue"))).append('"').append(",series=").append('"').append(prom((String)r.get("code"))).append('"').append("} ").append(r.get("v")).append('\n');
  b.append("# HELP ncd_withdrawals_total Withdrawn applications.\n# TYPE ncd_withdrawals_total counter\n");
  for(Map<String,Object> r:db.queryForList("select i.name issue,count(*) c from applications a join issues i on i.id=a.issue_id where a.status='WITHDRAWN' group by i.name"))
   b.append("ncd_withdrawals_total{issue=").append('"').append(prom((String)r.get("issue"))).append('"').append("} ").append(r.get("c")).append('\n');
  return b.append(prometheus.scrape()).toString();
 }
 private String prom(String value){return value.replace("\\","\\\\").replace("\n","\\n").replace("\"","\\\"");}
 private boolean exists(String sql, Object... args) {
  return Boolean.TRUE.equals(
          db.query(
                  sql,
                  (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                  args
          )
  );
 }
 private String sha(String s){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}

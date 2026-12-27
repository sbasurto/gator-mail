\set ON_ERROR_STOP on
begin;
do $test$
declare
    email text := (select concat(usuario_id,'@',mail_domain) from app_usuario_mail limit 1);
    folder text := 'hybrid-test';
    request jsonb := jsonb_build_object('email',email,'folder',folder,'uidValidity',88,'uidNext',3,
        'modSeq',4,'total',2,'unread',1,'reset',true,'messages',
        '[{"uid":1,"subject":"one","sent_epoch":1},{"uid":2,"subject":"two","sent_epoch":2}]'::jsonb);
    first_id bigint;
    second_id bigint;
begin
    perform mail_fn_cache_carpetas_guardar(jsonb_build_object('email',email,'folders',
        jsonb_build_array(jsonb_build_object('name',folder,'label',folder,'root',folder,'parent','')))::text);
    perform mail_fn_cache_mensajes_guardar(request::text);
    select r.mensaje_resumen_id into strict first_id from mail_mensajes_resumen r join mail_carpetas c using(carpeta_id)
     where c.carpeta_imap=folder and concat(c.usuario_id,'@',c.mail_domain)=email and r.mensaje_uid=1;
    select r.mensaje_resumen_id into strict second_id from mail_mensajes_resumen r join mail_carpetas c using(carpeta_id)
     where c.carpeta_imap=folder and concat(c.usuario_id,'@',c.mail_domain)=email and r.mensaje_uid=2;
    insert into mail_mensajes_contenido(mensaje_resumen_id,contenido,texto)
        values (first_id,'{}','one'),(second_id,'{}','two');
    insert into mail_mensajes_adjuntos(mensaje_resumen_id,parte,nombre,archivo,longitud,sha256)
        values (second_id,'1','a.pdf',gen_random_uuid(),100,decode(repeat('00',32),'hex'));
    assert (mail_fn_cache_mensajes_guardar((request || '{"revision":"2001-01-01T00:00:00Z","messages":[]}'::jsonb)::text)::jsonb ->> 'skipped')::boolean;
    assert exists(select from mail_mensajes_contenido where mensaje_resumen_id=first_id);
    request := request || '{"total":1,"messages":[{"uid":2,"subject":"two","sent_epoch":2}]}'::jsonb;
    perform mail_fn_cache_mensajes_guardar(request::text);
    assert not exists(select from mail_mensajes_contenido where mensaje_resumen_id=first_id);
    assert exists(select from mail_mensajes_contenido where mensaje_resumen_id=second_id), 'Lost unchanged body';
    assert exists(select from mail_mensajes_adjuntos where mensaje_resumen_id=second_id);
    perform mail_fn_cache_mensajes_guardar((request || '{"uidValidity":89}'::jsonb)::text);
    assert not exists(select from mail_mensajes_contenido where mensaje_resumen_id=second_id);
    assert not exists(select from mail_mensajes_adjuntos where mensaje_resumen_id=second_id);
end;
$test$;
rollback;

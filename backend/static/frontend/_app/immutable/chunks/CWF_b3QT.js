import"./DsnmJJEf.js";import{p as h,j as E,f as M,A as $,e as u,a as _,o as l,r as m,m as p,q as v,g as w,k as C,l as x,u as S,h as k}from"./S9O7oIoW.js";import{s as q}from"./Dv95eR9e.js";import{s as R,r as F}from"./CBtnRflj.js";import{I as H}from"./BfzjUhKS.js";import{i as j}from"./D1sIr9ba.js";import{yv as P,yw as Q,yx as U,d4 as D}from"./Bd1xni8w.js";import{L as J}from"./8Jhroejo.js";import{g as K}from"./CiHBgu9W.js";import{t as V}from"./Gsm-Chnh.js";import{H as W}from"./zA1NlG-k.js";var Y=new Set(["$$slots","$$events","$$legacy"]);function me(s,e){h(e,!0);let a=F(e,Y);const o=[["rect",{width:"8",height:"4",x:"8",y:"2",rx:"1",ry:"1"}],["path",{d:"M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"}],["path",{d:"M12 11h4"}],["path",{d:"M12 16h4"}],["path",{d:"M8 11h.01"}],["path",{d:"M8 16h.01"}]];H(s,R({name:"clipboard-list"},()=>a,{get iconNode(){return o},children:(n,d)=>{var t=E(),i=M(t);q(i,()=>e.children??$),u(n,t)},$$slots:{default:!0}})),_()}var z=new Set(["$$slots","$$events","$$legacy"]);function B(s,e){h(e,!0);let a=F(e,z);const o=[["path",{d:"m16 18 6-6-6-6"}],["path",{d:"m8 6-6 6 6 6"}]];H(s,R({name:"code"},()=>a,{get iconNode(){return o},children:(n,d)=>{var t=E(),i=M(t);q(i,()=>e.children??$),u(n,t)},$$slots:{default:!0}})),_()}var X=k('<div class="mb-4 w-full max-w-xl text-left"><p class="mb-2 text-xs text-muted-foreground"> </p> <div><!></div></div>'),Z=k('<div class="flex flex-col items-center justify-center py-8 text-center"><div class="mb-4 rounded-full bg-muted p-3"><!></div> <h3 class="mb-2 text-lg font-semibold"> </h3> <p class="mb-4 max-w-md text-sm text-muted-foreground"> </p> <!></div>');function pe(s,e){h(e,!0);function a(r){switch(r){case"gin":return`// In your Gin handler (otelgin puts the request span in c.Request.Context())
func MyHandler(c *gin.Context) {
    ctx, span := otel.Tracer("my-service").Start(c.Request.Context(), "db.query")
    defer span.End()

    rows, err := db.QueryContext(ctx, "SELECT * FROM users")
    // ...
}`;case"fiber":return`// In your Fiber handler (otelfiber puts the request span in c.UserContext())
func MyHandler(c *fiber.Ctx) error {
    ctx, span := otel.Tracer("my-service").Start(c.UserContext(), "db.query")
    defer span.End()

    rows, err := db.QueryContext(ctx, "SELECT * FROM users")
    // ...
    return c.JSON(rows)
}`;default:return`ctx, span := otel.Tracer("my-service").Start(ctx, "db.load")
// perform your operations here with ctx
span.End()`}}const o=S(()=>J.includes(e.framework)),n=S(()=>a(e.framework));var d=Z(),t=l(d),i=l(t);B(i,{class:"h-6 w-6 text-muted-foreground"}),m(t);var g=p(t,2),N=v(g,!0),y=p(g,2),O=v(y,!0),T=p(y,2);{var G=r=>{var c=X(),b=l(c),I=v(b,!0),f=p(b,2),L=l(f);W(L,{get language(){return K},get code(){return w(n)}}),m(f),m(c),C(A=>{x(I,A),D(f,1,`overflow-hidden rounded-md text-sm ${V.isDark?"dark-code":"light-code"}`)},[()=>U()]),u(r,c)};j(T,r=>{w(o)&&r(G)})}m(d),C((r,c)=>{x(N,r),x(O,c)},[()=>P(),()=>Q()]),u(s,d),_()}export{me as C,pe as S};

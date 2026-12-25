import"./DsnmJJEf.js";import{p as x,j as E,f as M,A as $,e as u,a as _,o as l,r as m,m as p,q as h,g as w,k as C,l as v,u as S,h as k}from"./D8XerTZr.js";import{s as q}from"./X3IlxhkH.js";import{s as R,r as F}from"./8hPg9jYq.js";import{I as H}from"./B3ydDXSF.js";import{i as A}from"./FZ592zEV.js";import{z1 as j,z2 as P,z3 as Q,d4 as U}from"./B2WFpgTT.js";import{L as D}from"./DU5zA7IU.js";import{g as J}from"./CiHBgu9W.js";import{t as K}from"./BZ-jwXu4.js";import{H as V}from"./D7pKALUp.js";var W=new Set(["$$slots","$$events","$$legacy"]);function me(s,e){x(e,!0);let a=F(e,W);const o=[["rect",{width:"8",height:"4",x:"8",y:"2",rx:"1",ry:"1"}],["path",{d:"M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"}],["path",{d:"M12 11h4"}],["path",{d:"M12 16h4"}],["path",{d:"M8 11h.01"}],["path",{d:"M8 16h.01"}]];H(s,R({name:"clipboard-list"},()=>a,{get iconNode(){return o},children:(n,d)=>{var t=E(),i=M(t);q(i,()=>e.children??$),u(n,t)},$$slots:{default:!0}})),_()}var Y=new Set(["$$slots","$$events","$$legacy"]);function B(s,e){x(e,!0);let a=F(e,Y);const o=[["path",{d:"m16 18 6-6-6-6"}],["path",{d:"m8 6-6 6 6 6"}]];H(s,R({name:"code"},()=>a,{get iconNode(){return o},children:(n,d)=>{var t=E(),i=M(t);q(i,()=>e.children??$),u(n,t)},$$slots:{default:!0}})),_()}var X=k('<div class="mb-4 w-full max-w-xl text-left"><p class="mb-2 text-xs text-muted-foreground"> </p> <div><!></div></div>'),Z=k('<div class="flex flex-col items-center justify-center py-8 text-center"><div class="mb-4 rounded-full bg-muted p-3"><!></div> <h3 class="mb-2 text-lg font-semibold"> </h3> <p class="mb-4 max-w-md text-sm text-muted-foreground"> </p> <!></div>');function pe(s,e){x(e,!0);function a(r){switch(r){case"gin":return`// In your Gin handler (otelgin puts the request span in c.Request.Context())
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
span.End()`}}const o=S(()=>D.includes(e.framework)),n=S(()=>a(e.framework));var d=Z(),t=l(d),i=l(t);B(i,{class:"h-6 w-6 text-muted-foreground"}),m(t);var g=p(t,2),N=h(g,!0),y=p(g,2),O=h(y,!0),T=p(y,2);{var G=r=>{var c=X(),b=l(c),I=h(b,!0),f=p(b,2),L=l(f);V(L,{get language(){return J},get code(){return w(n)}}),m(f),m(c),C(z=>{v(I,z),U(f,1,`overflow-hidden rounded-md text-sm ${K.isDark?"dark-code":"light-code"}`)},[()=>Q()]),u(r,c)};A(T,r=>{w(o)&&r(G)})}m(d),C((r,c)=>{v(N,r),v(O,c)},[()=>j(),()=>P()]),u(s,d),_()}export{me as C,pe as S};

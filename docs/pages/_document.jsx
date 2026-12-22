import { Html, Head, Main, NextScript } from "next/document";

const HOLIDAY_SEASON_SCRIPT =
  "(function(){var d=new Date(),m=d.getMonth(),n=d.getDate();if(m===11||(m===10&&n>=27)||(m===0&&n<=7))document.documentElement.classList.add('giving-season')})()";

export default function Document() {
  return (
    <Html lang="en">
      <Head />
      <body>
        <script dangerouslySetInnerHTML={{ __html: HOLIDAY_SEASON_SCRIPT }} />
        <Main />
        <NextScript />
      </body>
    </Html>
  );
}

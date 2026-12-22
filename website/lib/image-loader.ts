type ImageLoaderParams = {
  src: string;
  width: number;
  quality?: number;
};

const RASTER_RE = /\.(png|jpe?g|webp)$/i;
const IMG_HASH = process.env.NEXT_PUBLIC_IMG_HASH || "v1";

export default function imageLoader({ src, width }: ImageLoaderParams): string {
  if (
    process.env.NODE_ENV === "development" ||
    !src.startsWith("/") ||
    !RASTER_RE.test(src)
  ) {
    return src;
  }
  return `/_img/${IMG_HASH}/${width}${src}.webp`;
}

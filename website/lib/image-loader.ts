type ImageLoaderParams = {
  src: string;
  width: number;
  quality?: number;
};

const RASTER_RE = /\.(png|jpe?g|webp)$/i;

export default function imageLoader({ src, width }: ImageLoaderParams): string {
  if (
    process.env.NODE_ENV === "development" ||
    !src.startsWith("/") ||
    !RASTER_RE.test(src)
  ) {
    return src;
  }
  return `/_img/${width}${src}.webp`;
}

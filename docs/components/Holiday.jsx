export default function Holiday({ src, width, height, className, style }) {
  return (
    <img
      src={src}
      alt=""
      aria-hidden="true"
      width={width}
      height={height}
      loading="lazy"
      decoding="async"
      className={className ? `holiday-ornament ${className}` : "holiday-ornament"}
      style={{ userSelect: "none", ...style }}
    />
  );
}

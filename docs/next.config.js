const { readFileSync } = require('node:fs')
const { join } = require('node:path')

const withNextra = require('nextra')({
  theme: 'nextra-theme-docs',
  themeConfig: './theme.config.jsx',
  defaultShowCopyCode: true,
  flexsearch: {
    codeblocks: true
  }
})

// Next dev does not read Cloudflare's _redirects file, including the docs entry point.
async function redirects() {
  const rules = readFileSync(join(__dirname, 'public/_redirects'), 'utf8')
  return Array.from(
    rules.matchAll(/^(\/[^\s*]*)[ \t]+(\/\S+)[ \t]+301\s*$/gm),
    ([, source, destination]) => ({ source, destination, statusCode: 301 })
  )
}

module.exports = withNextra({
  ...(process.env.NODE_ENV === 'development' ? { redirects } : { output: 'export' }),
  basePath: '',
  images: {
    unoptimized: true
  }
})

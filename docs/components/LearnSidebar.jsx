import { createContext, useContext, useEffect, useState } from 'react'
import { useRouter } from 'next/router'
import { ArrowRightIcon } from 'nextra/icons'
import learnMeta from '../pages/learn/_meta.json'

// Nextra renders separators and their pages as siblings. Use the same metadata
// to associate them without moving the pages or changing their URLs.
const sectionByRoute = new Map()
const sectionTitles = new Set()
let section
for (const [key, item] of Object.entries(learnMeta)) {
  if (item.type === 'separator') {
    section = item.title
    sectionTitles.add(section)
  } else if (section) {
    sectionByRoute.set(key === 'index' ? '/learn' : `/learn/${key}`, section)
  }
}

const LearnSidebarContext = createContext(null)

export function LearnSidebarProvider({ children }) {
  const { pathname } = useRouter()
  const activeSection = sectionByRoute.get(pathname.split('/').slice(0, 3).join('/'))
  const [choices, setChoices] = useState({})

  useEffect(() => {
    setChoices(previous => {
      if (previous[activeSection] !== false) return previous
      const next = { ...previous }
      delete next[activeSection]
      return next
    })
  }, [pathname, activeSection])

  function isOpen(title) {
    return choices[title] ?? (title === activeSection)
  }

  function setOpen(title, open) {
    setChoices(previous => ({ ...previous, [title]: open }))
  }

  return (
    <LearnSidebarContext.Provider value={{ isOpen, setOpen }}>
      {children}
    </LearnSidebarContext.Provider>
  )
}

export function LearnSidebarTitle({ title, type, route }) {
  const { isOpen, setOpen } = useContext(LearnSidebarContext)
  if (type === 'separator' && sectionTitles.has(title)) {
    const expanded = isOpen(title)
    return (
      <button
        type="button"
        className="learn-section-toggle"
        aria-expanded={expanded}
        onClick={() => setOpen(title, !expanded)}
      >
        {title}
        <ArrowRightIcon aria-hidden="true" />
      </button>
    )
  }

  const section = type === 'doc' && sectionByRoute.get(route)
  if (section) {
    return (
      <span className="learn-page-title" data-collapsed={isOpen(section) ? undefined : ''}>
        {title}
      </span>
    )
  }
  return <>{title}</>
}

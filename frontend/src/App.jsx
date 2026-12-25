import React from 'react'
import { HashRouter, Routes, Route, useLocation } from 'react-router-dom'
import { AnimatePresence } from 'framer-motion'
import AppLayout from './components/AppLayout'
import HomeView from './views/HomeView'
import DetailView from './views/DetailView'
import PlayerView from './views/PlayerView'
import HistoryView from './views/HistoryView'
import LiveView from './views/LiveView'
import AdminView from './views/AdminView'
import { ADMIN_PORT } from './utils/identity'

function AnimatedRoutes() {
  const location = useLocation()
  return (
    <AnimatePresence mode="wait">
      <Routes location={location} key={location.pathname}>
        <Route path="/" element={<HomeView />} />
        <Route path="/detail" element={<DetailView />} />
        <Route path="/player" element={<PlayerView />} />
        <Route path="/history" element={<HistoryView />} />
        <Route path="/live" element={<LiveView />} />
      </Routes>
    </AnimatePresence>
  )
}

export default function App() {
  // 用 port 判断而不是发个请求去探：探测失败会把整个应用卡在 loading 上，
  // 而 port 是本地立刻可得的。window.location.port 在默认端口下是空串。
  if (window.location.port === ADMIN_PORT) {
    return <AdminView />
  }
  return (
    <HashRouter>
      <AppLayout>
        <AnimatedRoutes />
      </AppLayout>
    </HashRouter>
  )
}


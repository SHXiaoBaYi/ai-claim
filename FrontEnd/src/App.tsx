import { useEffect, useMemo, useRef } from 'react';
import { RouterProvider } from 'react-router-dom';
import { useSelector, useDispatch } from 'react-redux';
import { Spin, App as AntdApp, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import { createAppRouter } from '@/router';
import { getInfo } from '@/store/slices/userSlice';
import { StaticFunctionCapture } from '@/store/slices/staticFunctionSlice';
import { checkSessionApi } from '@/api/auth';
import type { RootState, AppDispatch } from '@/store';

dayjs.locale('zh-cn');

/**
 * 快捷入口若仍指向旧前缀（如 /shxby/claim/mine），而前端已部署在站点根，
 * React Router 会落到 * → /login。这里先把前缀剥掉再进路由。
 */
function normalizeClaimPublicPath() {
  try {
    const path = window.location.pathname || '';
    const markers = ['/claim/mine', '/claim/refs/', '/claim/advice/'];
    for (const marker of markers) {
      const idx = path.indexOf(marker);
      if (idx > 0) {
        const next = path.slice(idx) + window.location.search + window.location.hash;
        window.history.replaceState({}, '', next);
        return;
      }
    }
  } catch {
    // ignore
  }
}

normalizeClaimPublicPath();

/** 钉钉打开的理赔 H5：不进后台登录门，也不等 getInfo。 */
function isClaimPublicPath() {
  try {
    const path = window.location.pathname || '';
    return path.includes('/claim/refs') || path.includes('/claim/advice') || path.includes('/claim/mine');
  } catch {
    return false;
  }
}

export default function App() {
  const dispatch = useDispatch<AppDispatch>();
  const themeConfig = useSelector((state: RootState) => state.theme.config);
  const token = useSelector((state: RootState) => state.user.token);
  const menus = useSelector((state: RootState) => state.menu.menus);
  const routesLoaded = useSelector((state: RootState) => state.menu.routesLoaded);
  const claimPublic = isClaimPublicPath();

  const fetchingRef = useRef(false);

  useEffect(() => {
    if (claimPublic) {
      return;
    }
    if (token && !routesLoaded && !fetchingRef.current) {
      fetchingRef.current = true;
      dispatch(getInfo()).finally(() => {
        fetchingRef.current = false;
      });
    }
  }, [token, routesLoaded, dispatch, claimPublic]);

  // 定时探活：被其他设备强制下线后尽快跳回登录页
  useEffect(() => {
    if (!token || claimPublic) {
      return;
    }
    const timer = window.setInterval(() => {
      checkSessionApi().catch(() => {
        // 4011 / 401 由 request 拦截器处理跳转
      });
    }, 10000);
    return () => window.clearInterval(timer);
  }, [token, claimPublic]);

  // 免登 H5 始终走未登录路由，避免过期后台 token 卡住转圈或踢去扫码页
  const isLoggedIn = !claimPublic && !!token && routesLoaded;
  const showLoading = !claimPublic && !!token && !routesLoaded;
  // 登录态变化才重建路由；避免每次渲染 new createBrowserRouter 导致导航丢状态
  const router = useMemo(() => createAppRouter(menus, isLoggedIn), [menus, isLoggedIn]);

  return (
    <ConfigProvider
      locale={zhCN}
      theme={themeConfig}
    >
      <AntdApp message={{ maxCount: 1 }}>
        <StaticFunctionCapture />
        {showLoading ? (
          <div className='flex min-h-screen items-center justify-center'>
            <Spin size='large' />
          </div>
        ) : (
          <RouterProvider
            key={isLoggedIn ? 'in' : 'out'}
            router={router}
          />
        )}
      </AntdApp>
    </ConfigProvider>
  );
}

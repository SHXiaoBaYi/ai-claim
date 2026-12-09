import { useCallback, useEffect, useMemo, useState } from 'react';
import { Button, Empty, Spin, Tag, message } from 'antd';
import {
  getClaimMineBootstrapApi,
  openClaimMineApi,
  getClaimMineDetailApi,
  followClaimMineApi,
  type ClaimMineBootstrap,
  type ClaimMineDetail,
  type ClaimMineItem,
} from '@/api/claim';
import { withBase } from '@/utils/basePath';

declare global {
  interface Window {
    dd?: {
      config?: (opts: Record<string, unknown>) => void;
      ready?: (fn: () => void) => void;
      error?: (fn: (err: unknown) => void) => void;
      requestAuthCode?: (opts: {
        corpId: string;
        clientId?: string;
        onSuccess: (res: { code: string }) => void;
        onFail: (err: unknown) => void;
      }) => void;
      runtime?: {
        permission?: {
          requestAuthCode: (opts: {
            corpId: string;
            onSuccess: (res: { code: string }) => void;
            onFail: (err: unknown) => void;
          }) => void;
        };
      };
      biz?: {
        util?: {
          openLink?: (opts: { url: string; onSuccess?: () => void; onFail?: (err: unknown) => void }) => void;
        };
      };
    };
  }
}

const SESSION_KEY = 'claim-mine-session';

function statusColor(status?: string) {
  if (status === 'RECOMMENDED') return 'success';
  if (status === 'COLLECTING') return 'processing';
  if (status === 'CLOSED' || status === 'INTERRUPTED') return 'default';
  return 'default';
}

function loadScript(src: string) {
  return new Promise<void>((resolve, reject) => {
    if (document.querySelector(`script[src="${src}"]`)) {
      resolve();
      return;
    }
    const el = document.createElement('script');
    el.src = src;
    el.async = true;
    el.onload = () => resolve();
    el.onerror = () => reject(new Error('钉钉 JSAPI 加载失败'));
    document.head.appendChild(el);
  });
}

function pageUrlForSign() {
  return window.location.href.split('#')[0];
}

function queryParam(...keys: string[]) {
  const params = new URLSearchParams(window.location.search);
  for (const key of keys) {
    const value = params.get(key);
    if (value && value.trim() && !value.includes('$')) {
      return value.trim();
    }
  }
  return '';
}

function errText(err: unknown) {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'string') return err;
  try {
    return JSON.stringify(err);
  } catch {
    return '免登失败';
  }
}

function isMissingMicroAppError(err: unknown) {
  const text = errText(err);
  return (
    text.includes('域名微应用') ||
    /"errorCode"\s*:\s*"?9"?/.test(text) ||
    text.includes('errorCode":9') ||
    text.includes('errorCode":"9"')
  );
}

function microAppConfigHint() {
  return (
    '钉钉 error 9：当前企业下没有「应用首页地址」包含 47.103.191.164 的 H5 微应用。' +
    '「JS 安全域名」不等于应用首页——请到开放平台打开「钉钉应用配置」里同一个 AgentId 的应用 → 开发管理，' +
    '把「应用首页地址」「PC端首页地址」都改成 https://47.103.191.164/ ，保存并重新发布；' +
    '同时把 https://47.103.191.164/claim/mine 配进重定向 URL / 端内免登地址。'
  );
}

export default function ClaimMinePage() {
  const [loading, setLoading] = useState(true);
  const [boot, setBoot] = useState<ClaimMineBootstrap | null>(null);
  const [session, setSession] = useState(() => sessionStorage.getItem(SESSION_KEY) || '');
  const [items, setItems] = useState<ClaimMineItem[]>([]);
  const [robotCode, setRobotCode] = useState('');
  const [detail, setDetail] = useState<ClaimMineDetail | null>(null);
  const [failed, setFailed] = useState('');

  // 快捷入口 openapp 会把 $CORPID$ 替换进链接；免登优先用链接上的企业上下文
  const linkCorpId = useMemo(() => queryParam('corpId', 'corpid', 'CORPID'), []);

  const oauthCode = useMemo(() => {
    const params = new URLSearchParams(window.location.search);
    return params.get('code') || params.get('authCode') || '';
  }, []);

  const rememberSession = useCallback((value: string) => {
    setSession(value);
    if (value) {
      sessionStorage.setItem(SESSION_KEY, value);
    } else {
      sessionStorage.removeItem(SESSION_KEY);
    }
  }, []);

  const applyPage = useCallback(
    (page: { session?: string; robotCode?: string; items?: ClaimMineItem[] }) => {
      if (page.session) {
        rememberSession(page.session);
      }
      setRobotCode(page.robotCode || '');
      setItems(page.items || []);
    },
    [rememberSession],
  );

  const openWithCode = useCallback(
    async (authCode: string, mode: 'corp' | 'oauth') => {
      const page = await openClaimMineApi({ authCode, mode });
      applyPage(page);
    },
    [applyPage],
  );

  const requestCorpCode = useCallback(
    async (cfg: ClaimMineBootstrap) => {
      await loadScript('https://g.alicdn.com/dingding/dingtalk-jsapi/3.0.25/dingtalk.open.js');
      if (!window.dd) {
        throw new Error('当前不在钉钉内，无法免登');
      }
      const corpId = linkCorpId || cfg.corpId || '';
      if (!corpId) {
        throw new Error('缺少 corpId：请从机器人「历史档案」入口打开（链接需带钉钉企业信息）');
      }

      // 新版：不需要 dd.config，要求页面在微应用容器内打开
      if (typeof window.dd.requestAuthCode === 'function') {
        try {
          const code = await new Promise<string>((resolve, reject) => {
            window.dd!.requestAuthCode!({
              corpId,
              clientId: cfg.clientId || undefined,
              onSuccess: (res) => resolve(res.code),
              onFail: (err) => reject(err || new Error('获取免登码失败')),
            });
          });
          await openWithCode(code, 'corp');
          return;
        } catch (firstErr) {
          // error 9 再试旧接口也一样，直接抛出让上层提示改「应用首页」
          if (isMissingMicroAppError(firstErr)) {
            throw firstErr;
          }
          // 其他错误再试旧版 runtime.permission
        }
      }

      await new Promise<void>((resolve, reject) => {
        const timer = window.setTimeout(() => reject(new Error('钉钉 JSAPI 就绪超时')), 8000);
        window.dd!.error?.((err) => {
          window.clearTimeout(timer);
          reject(err || new Error('钉钉 JSAPI 配置失败'));
        });
        window.dd!.config?.({
          agentId: cfg.agentId,
          corpId,
          timeStamp: cfg.timeStamp,
          nonceStr: cfg.nonceStr,
          signature: cfg.signature,
          type: 0,
          jsApiList: ['runtime.permission.requestAuthCode'],
        });
        window.dd!.ready?.(() => {
          window.clearTimeout(timer);
          resolve();
        });
      });
      const code = await new Promise<string>((resolve, reject) => {
        window.dd!.runtime?.permission?.requestAuthCode({
          corpId,
          onSuccess: (res) => resolve(res.code),
          onFail: (err) => reject(err || new Error('获取免登码失败')),
        });
      });
      await openWithCode(code, 'corp');
    },
    [linkCorpId, openWithCode],
  );

  useEffect(() => {
    let cancelled = false;
    (async () => {
      setLoading(true);
      setFailed('');
      try {
        if (session) {
          try {
            const page = await openClaimMineApi({ session });
            if (!cancelled) {
              applyPage(page);
              setLoading(false);
              return;
            }
          } catch {
            rememberSession('');
          }
        }

        const cfg = await getClaimMineBootstrapApi(pageUrlForSign());
        if (cancelled) return;
        setBoot(cfg);
        setRobotCode(cfg.robotCode || '');

        if (oauthCode) {
          await openWithCode(oauthCode, 'oauth');
          sessionStorage.removeItem('claim-mine-oauth-tried');
          const clean = window.location.pathname + window.location.hash;
          window.history.replaceState({}, '', clean);
          return;
        }

        try {
          await requestCorpCode(cfg);
        } catch (err) {
          // error 9：只配了安全域名、没配应用首页时常见；先走 OAuth 回调回本页（需已配 redirect URI）
          if (isMissingMicroAppError(err) && cfg.oauthUrl) {
            const flag = 'claim-mine-oauth-tried';
            if (!sessionStorage.getItem(flag)) {
              sessionStorage.setItem(flag, '1');
              window.location.href = cfg.oauthUrl;
              return;
            }
            throw new Error(microAppConfigHint());
          }
          if (isMissingMicroAppError(err)) {
            throw new Error(microAppConfigHint());
          }
          throw new Error(
            `钉钉免登失败：${errText(err)}。请从机器人「历史档案」入口打开，并确认「钉钉应用配置」的 CorpId/AgentId 正确。`,
          );
        }
      } catch (err) {
        if (!cancelled) {
          setFailed(err instanceof Error ? err.message : '加载失败');
        }
      } finally {
        if (!cancelled) {
          setLoading(false);
        }
      }
    })();
    return () => {
      cancelled = true;
    };
  }, []);

  const openDetail = async (id: number) => {
    try {
      const data = await getClaimMineDetailApi(id, { session });
      setDetail(data);
    } catch (err) {
      message.error(err instanceof Error ? err.message : '打开失败');
    }
  };

  const tryOpenRobotChat = (scheme: string) => {
    if (!scheme) return;
    // PC 端 location.href = jump_to_robot_chat 常弹「请在手机端查看」后卡住；优先 JSAPI，失败不硬跳
    try {
      if (typeof window.dd?.biz?.util?.openLink === 'function') {
        window.dd.biz.util.openLink({
          url: scheme,
          onFail: () => {
            /* PC 可能不支持，服务端已 OTO 推送 */
          },
        });
        return;
      }
    } catch {
      /* ignore */
    }
    const ua = navigator.userAgent || '';
    const mobile = /Android|iPhone|iPad|iPod|Mobile/i.test(ua);
    if (mobile) {
      window.location.href = scheme;
    }
  };

  const continueAsk = async (row: ClaimMineDetail | ClaimMineItem) => {
    const hide = message.loading('正在载入档案并推送到机器人…', 0);
    try {
      const res = await followClaimMineApi(row.id, { session });
      hide();
      message.success(res.tip || (res.pushed ? '已推送到机器人会话' : '已载入档案'));
      const followText = res.followText || row.followText || `追问 #${row.id}`;
      const scheme =
        res.followScheme ||
        row.followScheme ||
        `dingtalk://dingtalkclient/action/jump_to_robot_chat?robotCode=${encodeURIComponent(robotCode || boot?.robotCode || '')}&content=${encodeURIComponent(followText)}`;
      tryOpenRobotChat(scheme);
    } catch (err) {
      hide();
      message.error(err instanceof Error ? err.message : '继续追问失败');
    }
  };

  if (loading) {
    return (
      <div className='flex min-h-screen items-center justify-center bg-neutral-50'>
        <Spin tip='正在识别钉钉账号…' />
      </div>
    );
  }

  if (failed) {
    return (
      <div className='mx-auto min-h-screen max-w-lg bg-neutral-50 px-4 py-8'>
        <h1 className='text-lg font-medium text-neutral-900'>历史档案</h1>
        <p className='mt-3 text-sm text-red-600'>{failed}</p>
        <p className='mt-2 text-sm text-neutral-500'>
          请从理赔机器人单聊里的「历史档案」入口重新打开。若已改应用首页仍失败，确认改的是「钉钉应用配置」里那个 AgentId
          对应的应用，并且已经点过「发布」。
        </p>
        <div className='mt-4 flex flex-wrap gap-2'>
          <Button
            type='primary'
            onClick={() => window.location.reload()}
          >
            重试
          </Button>
          {boot?.oauthUrl ? (
            <Button
              onClick={() => {
                sessionStorage.removeItem('claim-mine-oauth-tried');
                window.location.href = boot.oauthUrl!;
              }}
            >
              用钉钉授权打开
            </Button>
          ) : null}
        </div>
      </div>
    );
  }

  if (detail) {
    return (
      <div className='mx-auto min-h-screen max-w-lg bg-neutral-50 px-4 py-5'>
        <button
          type='button'
          className='text-sm text-blue-600'
          onClick={() => setDetail(null)}
        >
          ← 返回列表
        </button>
        <h1 className='mt-3 text-lg font-medium text-neutral-900'>档案 #{detail.id}</h1>
        <div className='mt-2 flex flex-wrap gap-2'>
          <Tag color={statusColor(detail.status)}>{detail.statusLabel || detail.status}</Tag>
          {detail.symptomCategory ? <Tag>{detail.symptomCategory}</Tag> : null}
        </div>
        <dl className='mt-4 space-y-2 text-sm'>
          {detail.customerName ? (
            <div>
              <dt className='text-neutral-400'>顾客</dt>
              <dd>{detail.customerName}</dd>
            </div>
          ) : null}
          {detail.productName ? (
            <div>
              <dt className='text-neutral-400'>产品</dt>
              <dd>{detail.productName}</dd>
            </div>
          ) : null}
          {detail.storeName ? (
            <div>
              <dt className='text-neutral-400'>门店</dt>
              <dd>{detail.storeName}</dd>
            </div>
          ) : null}
          {detail.symptom ? (
            <div>
              <dt className='text-neutral-400'>现象</dt>
              <dd className='whitespace-pre-wrap'>{detail.symptom}</dd>
            </div>
          ) : null}
        </dl>
        {detail.recommendation ? (
          <pre className='mt-4 rounded-lg bg-white p-4 text-sm leading-6 whitespace-pre-wrap text-neutral-800 shadow-sm'>
            {detail.recommendation}
          </pre>
        ) : (
          <p className='mt-4 text-sm text-neutral-500'>这张档案还没有综合建议。</p>
        )}
        <div className='mt-5 flex flex-col gap-2'>
          <Button
            type='primary'
            block
            onClick={() => void continueAsk(detail)}
          >
            继续追问
          </Button>
          {detail.adviceToken ? (
            <Button
              block
              href={withBase(`/claim/advice/${detail.adviceToken}`)}
            >
              打开综合建议页
            </Button>
          ) : null}
        </div>
        <p className='mt-3 text-xs text-neutral-400'>
          点「继续追问」会在服务端载入本档案并推送到理赔机器人：资料没收齐就继续问缺项，已出过建议则按这份档案重出建议。电脑端请回到机器人会话查看回复。
        </p>
      </div>
    );
  }

  return (
    <div className='mx-auto min-h-screen max-w-lg bg-neutral-50 px-4 py-5'>
      <h1 className='text-lg font-medium text-neutral-900'>历史档案</h1>
      <p className='mt-1 text-sm text-neutral-500'>
        只显示你跟理赔机器人聊过的档案。点「继续追问」会载入该档案并推送到机器人：没收齐的继续收集，已出建议的重新出一份。
      </p>
      {items.length === 0 ? (
        <div className='mt-10'>
          <Empty description='还没有档案' />
        </div>
      ) : (
        <ul className='mt-4 space-y-3'>
          {items.map((item) => (
            <li
              key={item.id}
              className='rounded-lg bg-white p-4 shadow-sm'
            >
              <div className='flex items-start justify-between gap-2'>
                <div>
                  <div className='text-sm font-medium text-neutral-900'>#{item.id}</div>
                  <div className='mt-1 text-sm text-neutral-700'>
                    {[item.customerName, item.productName].filter(Boolean).join(' · ') || '未填顾客/产品'}
                  </div>
                  {item.symptom ? <p className='mt-1 line-clamp-2 text-sm text-neutral-500'>{item.symptom}</p> : null}
                  {item.updateTime ? <p className='mt-1 text-xs text-neutral-400'>{item.updateTime}</p> : null}
                </div>
                <Tag color={statusColor(item.status)}>{item.statusLabel || item.status}</Tag>
              </div>
              <div className='mt-3 flex gap-2'>
                <Button
                  size='small'
                  onClick={() => void openDetail(item.id)}
                >
                  详情
                </Button>
                <Button
                  size='small'
                  type='primary'
                  onClick={() => void continueAsk(item)}
                >
                  继续追问
                </Button>
              </div>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

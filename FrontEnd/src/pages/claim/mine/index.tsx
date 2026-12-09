import { useCallback, useEffect, useMemo, useState } from 'react';
import { Button, Empty, Spin, Tag, message } from 'antd';
import {
  getClaimMineBootstrapApi,
  openClaimMineApi,
  getClaimMineDetailApi,
  type ClaimMineBootstrap,
  type ClaimMineDetail,
  type ClaimMineItem,
} from '@/api/claim';
import { withBase } from '@/utils/basePath';

declare global {
  interface Window {
    dd?: {
      config: (opts: Record<string, unknown>) => void;
      ready: (fn: () => void) => void;
      error: (fn: (err: unknown) => void) => void;
      runtime?: {
        permission?: {
          requestAuthCode: (opts: {
            corpId: string;
            onSuccess: (res: { code: string }) => void;
            onFail: (err: unknown) => void;
          }) => void;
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

export default function ClaimMinePage() {
  const [loading, setLoading] = useState(true);
  const [boot, setBoot] = useState<ClaimMineBootstrap | null>(null);
  const [session, setSession] = useState(() => sessionStorage.getItem(SESSION_KEY) || '');
  const [items, setItems] = useState<ClaimMineItem[]>([]);
  const [robotCode, setRobotCode] = useState('');
  const [detail, setDetail] = useState<ClaimMineDetail | null>(null);
  const [failed, setFailed] = useState('');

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
      await new Promise<void>((resolve, reject) => {
        window.dd!.error((err) => reject(err || new Error('钉钉 JSAPI 配置失败')));
        window.dd!.config({
          agentId: cfg.agentId,
          corpId: cfg.corpId,
          timeStamp: cfg.timeStamp,
          nonceStr: cfg.nonceStr,
          signature: cfg.signature,
          type: 0,
          jsApiList: ['runtime.permission.requestAuthCode'],
        });
        window.dd!.ready(() => resolve());
      });
      const code = await new Promise<string>((resolve, reject) => {
        window.dd!.runtime?.permission?.requestAuthCode({
          corpId: cfg.corpId || '',
          onSuccess: (res) => resolve(res.code),
          onFail: (err) => reject(err || new Error('获取免登码失败')),
        });
      });
      await openWithCode(code, 'corp');
    },
    [openWithCode],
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
          const clean = window.location.pathname + window.location.hash;
          window.history.replaceState({}, '', clean);
          return;
        }

        try {
          await requestCorpCode(cfg);
        } catch (err) {
          if (cfg.oauthUrl) {
            window.location.href = cfg.oauthUrl;
            return;
          }
          throw err;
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

  const continueAsk = async (row: ClaimMineDetail | ClaimMineItem) => {
    const followText = 'followText' in row && row.followText ? row.followText : `追问 #${row.id}`;
    const scheme =
      'followScheme' in row && row.followScheme
        ? row.followScheme
        : `dingtalk://dingtalkclient/action/jump_to_robot_chat?robotCode=${encodeURIComponent(robotCode || boot?.robotCode || '')}&content=${encodeURIComponent(followText)}`;
    try {
      await navigator.clipboard?.writeText(followText);
      message.success(`已复制「${followText}」，正在打开机器人会话`);
    } catch {
      message.info(`请回机器人会话发送：${followText}`);
    }
    window.location.href = scheme;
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
          请在钉钉里打开本页；并确认「钉钉应用配置」已填 CorpId / AgentId，站点域名已加入 JS 安全域名与回调地址。
        </p>
        {boot?.oauthUrl ? (
          <Button
            className='mt-4'
            type='primary'
            onClick={() => {
              window.location.href = boot.oauthUrl!;
            }}
          >
            用钉钉授权打开
          </Button>
        ) : null}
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
          点「继续追问」会复制「{detail.followText || `追问 #${detail.id}`}
          」并尝试回到机器人会话。若未自动发送，粘贴发送即可。
        </p>
      </div>
    );
  }

  return (
    <div className='mx-auto min-h-screen max-w-lg bg-neutral-50 px-4 py-5'>
      <h1 className='text-lg font-medium text-neutral-900'>历史档案</h1>
      <p className='mt-1 text-sm text-neutral-500'>只显示你跟理赔机器人聊过的档案。点开可看详情或继续追问。</p>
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

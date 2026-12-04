export const name = 'kai-plugin-hello'
export const version = '1.0.0'

export async function apply(ctx) {
  ctx.tools.register({
    name: 'plugin_hello',
    description: '示例代码插件工具：向指定名字问好。',
    parameters: {
      type: 'object',
      properties: { name: { type: 'string', description: '要问候的名字' } },
      required: ['name'],
    },
    async execute(args) {
      const who = String((args && args.name) || '').trim() || '世界'
      ctx.logger.info('hello tool called for', who)
      return '你好，' + who + '！这条结果来自本地 Node 代码插件。'
    },
  })
  ctx.prompt.append('【插件】当用户要求使用 hello 插件时，调用 plugin_hello 工具。')
}

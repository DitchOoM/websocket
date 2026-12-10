import type {SidebarsConfig} from '@docusaurus/plugin-content-docs';

const sidebars: SidebarsConfig = {
  docsSidebar: [
    'intro',
    'getting-started',
    {
      type: 'category',
      label: 'Core Concepts',
      items: [
        'core-concepts/messages-and-ends',
        'core-concepts/compression',
      ],
    },
    {
      type: 'category',
      label: 'Guides',
      items: [
        'guides/stacking-protocols',
      ],
    },
  ],
};

export default sidebars;

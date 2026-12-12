import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import counterEn from '@counter/i18n/en';
import counterRu from '@counter/i18n/ru';
import en from './en';
import ru from './ru';

void i18n
  .use(initReactI18next)
  .init({
    resources: {
      en: {
        translation: { ...en, inflation: counterEn.inflation, sync: counterEn.sync },
      },
      ru: {
        translation: { ...ru, inflation: counterRu.inflation, sync: counterRu.sync },
      },
    },
    lng: 'en',
    fallbackLng: 'en',
    interpolation: {
      escapeValue: false,
    },
  });

export default i18n;

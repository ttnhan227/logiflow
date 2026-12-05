import api from './api';

const getMyOrders = async () => {
  const response = await api.get('/customer/me/orders');
  return response.data;
};

const trackOrder = async (orderId) => {
  const encodedId = encodeURIComponent(String(orderId).trim());
  const response = await api.get(`/customer/me/orders/${encodedId}/track`);
  return response.data;
};

const customerService = {
  getMyOrders,
  trackOrder,
};

export default customerService;
